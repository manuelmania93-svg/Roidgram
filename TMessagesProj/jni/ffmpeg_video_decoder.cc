/*
 * ffmpeg software video/audio decoder for the oversize-compression fallback path.
 *
 * Used when the platform MediaCodec decode path stalls (observed on Red Magic 4K60 HEVC
 * sources: hardware decode to the GL pipeline crawls at ~0.4 fps). The bundled ffmpeg
 * already ships hevc/h264/vp8/vp9/av1(dav1d) decoders, so this adds no size or license
 * change. Output is I420 video at a caller-chosen size and 44.1 kHz stereo s16 PCM,
 * both fed into MediaCodec encoders by FfmpegFallbackConvertor.
 */

#include <jni.h>
#include <android/log.h>
#include <cstring>
#include <vector>

extern "C" {
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libswscale/swscale.h>
#include <libswresample/swresample.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
}

#define LOG_TAG "FfmpegVideoDecoder"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

struct FfmpegVideoCtx {
    AVFormatContext* fmt = nullptr;
    AVCodecContext* vdec = nullptr;
    AVCodecContext* adec = nullptr;
    SwsContext* sws = nullptr;
    SwrContext* swr = nullptr;
    AVFrame* frame = nullptr;
    AVPacket* pkt = nullptr;
    int vstream = -1;
    int astream = -1;
    int outW = 0;
    int outH = 0;
    bool fileEof = false;
    bool videoFlushed = false;
    bool audioFlushed = false;
    bool videoEof = false;
    bool audioEof = false;
    std::vector<uint8_t> audioBuf;
    size_t audioBufOff = 0;
    int64_t audioBufPtsUs = 0;
};

const int AUDIO_RATE = 44100;
const int AUDIO_CH = 2;

int64_t toUs(int64_t ts, AVRational tb) {
    if (ts == AV_NOPTS_VALUE) return 0;
    return av_rescale_q(ts, tb, AVRational{1, 1000000});
}

AVCodecContext* openDecoder(AVFormatContext* fmt, AVMediaType type, int* streamOut) {
    int s = av_find_best_stream(fmt, type, -1, -1, nullptr, 0);
    if (s < 0) return nullptr;
    const AVCodec* codec = avcodec_find_decoder(fmt->streams[s]->codecpar->codec_id);
    if (codec == nullptr) return nullptr;
    AVCodecContext* ctx = avcodec_alloc_context3(codec);
    if (ctx == nullptr) return nullptr;
    if (avcodec_parameters_to_context(ctx, fmt->streams[s]->codecpar) < 0) {
        avcodec_free_context(&ctx);
        return nullptr;
    }
    AVDictionary* opts = nullptr;
    av_dict_set(&opts, "threads", "auto", 0);
    if (avcodec_open2(ctx, codec, &opts) < 0) {
        av_dict_free(&opts);
        avcodec_free_context(&ctx);
        return nullptr;
    }
    av_dict_free(&opts);
    *streamOut = s;
    return ctx;
}

void closeCtx(FfmpegVideoCtx* c) {
    if (c == nullptr) return;
    if (c->sws != nullptr) sws_freeContext(c->sws);
    if (c->swr != nullptr) swr_free(&c->swr);
    if (c->vdec != nullptr) avcodec_free_context(&c->vdec);
    if (c->adec != nullptr) avcodec_free_context(&c->adec);
    if (c->frame != nullptr) av_frame_free(&c->frame);
    if (c->pkt != nullptr) av_packet_free(&c->pkt);
    if (c->fmt != nullptr) avformat_close_input(&c->fmt);
    delete c;
}

// Pulls one decoded video frame into c->frame. Returns 1 frame ready, 0 EOF, <0 error.
int nextVideoFrame(FfmpegVideoCtx* c) {
    if (c->videoEof) return 0;
    for (;;) {
        int rr = avcodec_receive_frame(c->vdec, c->frame);
        if (rr == 0) return 1;
        if (rr != AVERROR(EAGAIN)) {
            if (rr == AVERROR_EOF) { c->videoEof = true; return 0; }
            LOGE("video receive error %d", rr);
            return -1;
        }
        if (!c->fileEof) {
            int rd = av_read_frame(c->fmt, c->pkt);
            if (rd < 0) {
                c->fileEof = true;
            } else if (c->pkt->stream_index == c->vstream) {
                avcodec_send_packet(c->vdec, c->pkt);
                av_packet_unref(c->pkt);
                continue;
            } else if (c->pkt->stream_index == c->astream && c->adec != nullptr) {
                // Stash for the audio path: send immediately, receive later.
                avcodec_send_packet(c->adec, c->pkt);
                av_packet_unref(c->pkt);
                continue;
            } else {
                av_packet_unref(c->pkt);
                continue;
            }
        }
        if (c->fileEof && !c->videoFlushed) {
            c->videoFlushed = true;
            avcodec_send_packet(c->vdec, nullptr);
        }
    }
}

// Fills c->audioBuf with one decoded+resampled chunk if empty. Returns 1 ready, 0 EOF, <0 error.
int fillAudio(FfmpegVideoCtx* c) {
    if (c->adec == nullptr || c->audioEof) return 0;
    if (c->audioBufOff < c->audioBuf.size()) return 1;
    c->audioBuf.clear();
    c->audioBufOff = 0;
    for (;;) {
        int rr = avcodec_receive_frame(c->adec, c->frame);
        if (rr == 0) {
            AVStream* st = c->fmt->streams[c->astream];
            int64_t pts = toUs(c->frame->best_effort_timestamp, st->time_base);
            uint8_t* out = nullptr;
            int outSamples = av_rescale_rnd(c->frame->nb_samples, AUDIO_RATE, c->adec->sample_rate, AV_ROUND_UP);
            av_samples_alloc(&out, nullptr, AUDIO_CH, outSamples, AV_SAMPLE_FMT_S16, 0);
            int got = swr_convert(c->swr, &out, outSamples,
                                  (const uint8_t**) c->frame->extended_data, c->frame->nb_samples);
            if (got > 0) {
                size_t bytes = (size_t) got * AUDIO_CH * 2;
                c->audioBuf.assign(out, out + bytes);
                c->audioBufPtsUs = pts;
            }
            av_freep(&out);
            av_frame_unref(c->frame);
            if (!c->audioBuf.empty()) return 1;
            continue;
        }
        if (rr != AVERROR(EAGAIN)) {
            if (rr == AVERROR_EOF) { c->audioEof = true; return 0; }
            LOGE("audio receive error %d", rr);
            return -1;
        }
        if (!c->fileEof) {
            int rd = av_read_frame(c->fmt, c->pkt);
            if (rd < 0) {
                c->fileEof = true;
            } else if (c->pkt->stream_index == c->astream) {
                avcodec_send_packet(c->adec, c->pkt);
                av_packet_unref(c->pkt);
                continue;
            } else if (c->pkt->stream_index == c->vstream && c->vdec != nullptr) {
                avcodec_send_packet(c->vdec, c->pkt);
                av_packet_unref(c->pkt);
                continue;
            } else {
                av_packet_unref(c->pkt);
                continue;
            }
        }
        if (c->fileEof && !c->audioFlushed) {
            c->audioFlushed = true;
            avcodec_send_packet(c->adec, nullptr);
        }
    }
}

} // namespace

extern "C" JNIEXPORT jlong Java_org_telegram_messenger_video_FfmpegVideoDecoder_nativeOpen(
        JNIEnv* env, jclass, jstring path, jint outW, jint outH) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    FfmpegVideoCtx* c = new FfmpegVideoCtx();
    c->outW = outW;
    c->outH = outH;
    bool ok = false;
    do {
        if (avformat_open_input(&c->fmt, p, nullptr, nullptr) < 0) break;
        if (avformat_find_stream_info(c->fmt, nullptr) < 0) break;
        c->vdec = openDecoder(c->fmt, AVMEDIA_TYPE_VIDEO, &c->vstream);
        if (c->vdec == nullptr) break;
        c->adec = openDecoder(c->fmt, AVMEDIA_TYPE_AUDIO, &c->astream);
        c->frame = av_frame_alloc();
        c->pkt = av_packet_alloc();
        if (c->frame == nullptr || c->pkt == nullptr) break;
        if (c->adec != nullptr) {
            AVChannelLayout outLayout = AV_CHANNEL_LAYOUT_STEREO;
            swr_alloc_set_opts2(&c->swr, &outLayout, AV_SAMPLE_FMT_S16, AUDIO_RATE,
                                &c->adec->ch_layout, c->adec->sample_fmt, c->adec->sample_rate,
                                0, nullptr);
            if (c->swr == nullptr || swr_init(c->swr) < 0) break;
        }
        ok = true;
    } while (false);
    env->ReleaseStringUTFChars(path, p);
    if (!ok) {
        closeCtx(c);
        return 0;
    }
    LOGW("opened %dx%d vstream=%d astream=%d", c->vdec->width, c->vdec->height, c->vstream, c->astream);
    return (jlong) c;
}

extern "C" JNIEXPORT jlongArray Java_org_telegram_messenger_video_FfmpegVideoDecoder_nativeInfo(
        JNIEnv* env, jclass, jlong handle) {
    FfmpegVideoCtx* c = (FfmpegVideoCtx*) handle;
    jlongArray arr = env->NewLongArray(5);
    if (arr == nullptr) return nullptr;
    AVStream* st = c->fmt->streams[c->vstream];
    AVRational fr = av_guess_frame_rate(c->fmt, st, nullptr);
    jlong v[5];
    v[0] = c->vdec->width;
    v[1] = c->vdec->height;
    v[2] = fr.num > 0 && fr.den > 0 ? (jlong) (fr.num * 1000LL / fr.den) : 0;
    v[3] = c->fmt->duration > 0 ? c->fmt->duration : 0;
    v[4] = c->adec != nullptr ? 1 : 0;
    env->SetLongArrayRegion(arr, 0, 5, v);
    return arr;
}

extern "C" JNIEXPORT jlong Java_org_telegram_messenger_video_FfmpegVideoDecoder_nativeNextVideoFrame(
        JNIEnv* env, jclass, jlong handle, jobject dst) {
    FfmpegVideoCtx* c = (FfmpegVideoCtx*) handle;
    uint8_t* buf = (uint8_t*) env->GetDirectBufferAddress(dst);
    jlong cap = env->GetDirectBufferCapacity(dst);
    if (buf == nullptr || cap < (jlong) c->outW * c->outH * 3 / 2) return -2;
    int r = nextVideoFrame(c);
    if (r <= 0) return r == 0 ? -1 : -2;
    if (c->sws == nullptr) {
        c->sws = sws_getContext(c->frame->width, c->frame->height, (AVPixelFormat) c->frame->format,
                                c->outW, c->outH, AV_PIX_FMT_YUV420P,
                                SWS_BILINEAR, nullptr, nullptr, nullptr);
        if (c->sws == nullptr) {
            LOGE("sws_getContext failed %dx%d fmt=%d", c->frame->width, c->frame->height, c->frame->format);
            return -2;
        }
        LOGW("swscale %dx%d fmt=%d -> %dx%d i420", c->frame->width, c->frame->height,
             c->frame->format, c->outW, c->outH);
    }
    uint8_t* dstData[4] = {buf, buf + c->outW * c->outH, buf + c->outW * c->outH * 5 / 4, nullptr};
    int dstStride[4] = {c->outW, c->outW / 2, c->outW / 2, 0};
    sws_scale(c->sws, c->frame->data, c->frame->linesize, 0, c->frame->height, dstData, dstStride);
    AVStream* st = c->fmt->streams[c->vstream];
    int64_t pts = toUs(c->frame->best_effort_timestamp, st->time_base);
    av_frame_unref(c->frame);
    return pts;
}

extern "C" JNIEXPORT jint Java_org_telegram_messenger_video_FfmpegVideoDecoder_nativeNextAudioChunk(
        JNIEnv* env, jclass, jlong handle, jobject dst, jlongArray ptsOut) {
    FfmpegVideoCtx* c = (FfmpegVideoCtx*) handle;
    if (c->adec == nullptr) return -3;
    uint8_t* buf = (uint8_t*) env->GetDirectBufferAddress(dst);
    jlong cap = env->GetDirectBufferCapacity(dst);
    if (buf == nullptr || cap <= 0) return -2;
    int r = fillAudio(c);
    if (r <= 0) return r == 0 ? -1 : -2;
    size_t avail = c->audioBuf.size() - c->audioBufOff;
    size_t n = avail < (size_t) cap ? avail : (size_t) cap;
    // keep whole samples
    n -= n % (AUDIO_CH * 2);
    if (n == 0) return -2;
    memcpy(buf, c->audioBuf.data() + c->audioBufOff, n);
    int64_t pts = c->audioBufPtsUs +
            (int64_t) c->audioBufOff * 1000000LL / (AUDIO_RATE * AUDIO_CH * 2);
    c->audioBufOff += n;
    if (ptsOut != nullptr && env->GetArrayLength(ptsOut) > 0) {
        env->SetLongArrayRegion(ptsOut, 0, 1, &pts);
    }
    return (jint) n;
}

extern "C" JNIEXPORT void Java_org_telegram_messenger_video_FfmpegVideoDecoder_nativeClose(
        JNIEnv*, jclass, jlong handle) {
    closeCtx((FfmpegVideoCtx*) handle);
}
