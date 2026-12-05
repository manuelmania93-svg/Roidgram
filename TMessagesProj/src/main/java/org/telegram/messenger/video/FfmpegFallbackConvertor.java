package org.telegram.messenger.video;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.Image;

import org.telegram.messenger.MediaController;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * Fallback converter for sources the platform decode path stalls on (seen: Red Magic 4K60 HEVC
 * decoding at ~0.4 fps through the GL pipeline). Decodes with the bundled ffmpeg (multithreaded,
 * handles 10-bit HEVC), scales to the target size in swscale, encodes H.264 + AAC through
 * MediaCodec with byte-buffer input, muxes with MediaMuxer. No GL, no filters: plain sends only.
 */
public class FfmpegFallbackConvertor {

    public static class ConvertException extends RuntimeException {
        public ConvertException(String m) { super(m); }
        public ConvertException(String m, Throwable t) { super(m, t); }
    }

    private static final int AUDIO_RATE = 44100;
    private static final int AUDIO_CH = 2;
    private static final long TIMEOUT = 10_000;

    /** Returns encoded video byte count; throws ConvertException on failure, ConversionCanceled on cancel. */
    public static long convert(String src, File out, int outW, int outH, int fps, int rotation,
                               int videoBps, int audioBps, long durationUs,
                               MediaController.VideoConvertorListener callback) {
        return convert(src, out, outW, outH, fps, rotation, videoBps, audioBps, durationUs, callback, 0, -1);
    }

    /**
     * Trim variant for the Exact custom cut: frames before startUs are decoded and skipped
     * (ffmpeg has no seek here), the encode stops at endUs (<=0 = to the end).
     */
    public static long convert(String src, File out, int outW, int outH, int fps, int rotation,
                               int videoBps, int audioBps, long durationUs,
                               MediaController.VideoConvertorListener callback, long startUs, long endUs) {
        FfmpegVideoDecoder dec = FfmpegVideoDecoder.open(src, outW, outH);
        if (dec == null) throw new ConvertException("ffmpeg open failed");
        MediaCodec venc = null, aenc = null;
        MediaMuxer muxer = null;
        try {
            MediaFormat vf = MediaFormat.createVideoFormat("video/avc", outW, outH);
            vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            vf.setInteger(MediaFormat.KEY_BIT_RATE, videoBps);
            vf.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            vf.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            venc = createAvcEncoder(vf);

            if (dec.hasAudio) {
                MediaFormat af = MediaFormat.createAudioFormat("audio/mp4a-latm", AUDIO_RATE, AUDIO_CH);
                af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                af.setInteger(MediaFormat.KEY_BIT_RATE, audioBps);
                aenc = MediaCodec.createEncoderByType("audio/mp4a-latm");
                aenc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                aenc.start();
            }

            muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 90 || rotation == 180 || rotation == 270) {
                muxer.setOrientationHint(rotation);
            }

            ByteBuffer vBuf = ByteBuffer.allocateDirect(outW * outH * 3 / 2);
            ByteBuffer aBuf = ByteBuffer.allocateDirect(64 * 1024);
            long[] ptsOut = new long[1];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            long frameIntervalUs = 1_000_000L / Math.max(1, fps);
            long nextDue = Long.MIN_VALUE;
            long firstPts = -1;
            boolean videoInputDone = false, audioInputDone = aenc == null;
            boolean videoEosOut = false, audioEosOut = aenc == null;
            int vTrack = -1, aTrack = -1;
            boolean muxerStarted = false;
            long written = 0;
            long lastCancelCheck = 0;
            long startedAt = System.currentTimeMillis();

            while (!videoEosOut || !audioEosOut) {
                long now = System.currentTimeMillis();
                if (now - lastCancelCheck > 500) {
                    lastCancelCheck = now;
                    if (callback != null && callback.checkConversionCanceled()) {
                        throw new ConvertException("canceled");
                    }
                }
                // feed video
                if (!videoInputDone) {
                    long pts = dec.nextVideoFrame(vBuf);
                    if (pts == -1) {
                        videoInputDone = true;
                        queueEncoderEos(venc);
                    } else if (pts < 0) {
                        throw new ConvertException("ffmpeg video decode error");
                    } else if (endUs > 0 && pts >= endUs) {
                        videoInputDone = true;
                        queueEncoderEos(venc);
                    } else if (startUs > 0 && pts < startUs) {
                        // before the chosen range: decoded and discarded
                    } else {
                        if (firstPts < 0) firstPts = pts;
                        long rel = pts - firstPts;
                        if (rel >= nextDue) {
                            nextDue = rel + frameIntervalUs;
                            com.radolyn.ayugram.transfer.LockedTransferRunner.noteDecoded(pts - (startUs > 0 ? startUs : 0), true);
                            feedVideoEncoder(venc, vBuf, outW, outH, rel);
                        }
                    }
                }
                // feed audio
                if (!audioInputDone) {
                    int n = dec.nextAudioChunk(aBuf, ptsOut);
                    if (n < 0) {
                        audioInputDone = true;
                        queueEncoderEos(aenc);
                    } else if (endUs > 0 && ptsOut[0] >= endUs) {
                        audioInputDone = true;
                        queueEncoderEos(aenc);
                    } else if (n > 0 && ptsOut[0] >= startUs) {
                        long audioBase = firstPts >= 0 ? firstPts : Math.max(0, startUs);
                        feedAudioEncoder(aenc, aBuf, n, Math.max(0, ptsOut[0] - audioBase));
                    }
                }
                // collect output formats, then start the muxer once all tracks are known
                if (!muxerStarted) {
                    if (vTrack < 0 && peekFormat(venc, info)) {
                        vTrack = muxer.addTrack(venc.getOutputFormat());
                    }
                    if (aenc != null && aTrack < 0 && peekFormat(aenc, info)) {
                        aTrack = muxer.addTrack(aenc.getOutputFormat());
                    }
                    if (vTrack >= 0 && (aenc == null || aTrack >= 0)) {
                        muxer.start();
                        muxerStarted = true;
                    }
                    if (System.currentTimeMillis() - startedAt > 60_000) {
                        throw new ConvertException("encoder produced no output format");
                    }
                } else {
                    if (!videoEosOut) {
                        DrainResult d = drainToMuxer(venc, info, muxer, vTrack);
                        videoEosOut = d.eos;
                        if (d.bytes > 0) {
                            written += d.bytes;
                            com.radolyn.ayugram.transfer.LockedTransferRunner.noteEncoded(d.lastPts, d.bytes);
                        }
                    }
                    if (!audioEosOut) {
                        DrainResult d = drainToMuxer(aenc, info, muxer, aTrack);
                        audioEosOut = d.eos;
                    }
                }
            }
            if (!muxerStarted) throw new ConvertException("encoder produced no format");
            return written;
        } catch (ConvertException e) {
            throw e;
        } catch (Exception e) {
            throw new ConvertException("ffmpeg fallback convert failed: " + e, e);
        } finally {
            dec.close();
            try { if (venc != null) { venc.stop(); venc.release(); } } catch (Throwable ignore) {}
            try { if (aenc != null) { aenc.stop(); aenc.release(); } } catch (Throwable ignore) {}
            try { if (muxer != null) { muxer.stop(); muxer.release(); } } catch (Throwable ignore) {}
        }
    }

    private static MediaCodec createAvcEncoder(MediaFormat format) throws Exception {
        // same exclusion list as the main convertor: a hung default encoder is skipped here too
        for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
            if (!ci.isEncoder()) continue;
            boolean ok = false;
            for (String t : ci.getSupportedTypes()) {
                if (t.equalsIgnoreCase("video/avc")) ok = true;
            }
            if (!ok || MediaCodecVideoConvertor.excludedAvcEncoders.contains(ci.getName())) continue;
            try {
                MediaCodec c = MediaCodec.createByCodecName(ci.getName());
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                c.start();
                return c;
            } catch (Throwable ignore) {}
        }
        throw new ConvertException("no working H.264 encoder");
    }

    private static void feedVideoEncoder(MediaCodec enc, ByteBuffer i420, int w, int h, long ptsUs) throws Exception {
        int idx = enc.dequeueInputBuffer(TIMEOUT);
        if (idx < 0) throw new ConvertException("video encoder input starved");
        Image img = enc.getInputImage(idx);
        if (img == null) throw new ConvertException("no input image");
        copyI420ToImage(i420, w, h, img);
        img.close();
        enc.queueInputBuffer(idx, 0, w * h * 3 / 2, ptsUs, 0);
    }

    private static void feedAudioEncoder(MediaCodec enc, ByteBuffer pcm, int bytes, long ptsUs) throws Exception {
        int idx = enc.dequeueInputBuffer(TIMEOUT);
        if (idx < 0) throw new ConvertException("audio encoder input starved");
        ByteBuffer b = enc.getInputBuffer(idx);
        b.clear();
        pcm.position(0);
        pcm.limit(bytes);
        b.put(pcm);
        enc.queueInputBuffer(idx, 0, bytes, ptsUs, 0);
    }

    private static void queueEncoderEos(MediaCodec enc) {
        try {
            int idx = enc.dequeueInputBuffer(TIMEOUT);
            if (idx >= 0) {
                enc.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
        } catch (Throwable ignore) {}
    }

    /** Dequeues until INFO_OUTPUT_FORMAT_CHANGED (releasing nothing else). True once the format is known. */
    private static boolean peekFormat(MediaCodec enc, MediaCodec.BufferInfo info) {
        int s = enc.dequeueOutputBuffer(info, 0);
        if (s == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) return true;
        if (s >= 0) {
            // should not happen before the format change, but never leak the buffer
            enc.releaseOutputBuffer(s, false);
        }
        return false;
    }

    private static class DrainResult {
        int bytes;
        long lastPts;
        boolean eos;
    }

    private static DrainResult drainToMuxer(MediaCodec enc, MediaCodec.BufferInfo info, MediaMuxer muxer, int track) {
        DrainResult r = new DrainResult();
        for (;;) {
            int s = enc.dequeueOutputBuffer(info, 0);
            if (s == MediaCodec.INFO_TRY_AGAIN_LATER || s == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) return r;
            if (s < 0) continue;
            ByteBuffer b = enc.getOutputBuffer(s);
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                b.position(info.offset);
                b.limit(info.offset + info.size);
                muxer.writeSampleData(track, b, info);
                r.bytes += info.size;
                r.lastPts = info.presentationTimeUs;
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) r.eos = true;
            enc.releaseOutputBuffer(s, false);
            if (r.eos) return r;
        }
    }

    /** Copies packed I420 into the encoder's input Image, honoring row/pixel strides. */
    private static void copyI420ToImage(ByteBuffer i420, int w, int h, Image img) {
        byte[] src = new byte[w * h * 3 / 2];
        i420.position(0);
        i420.get(src);
        int ySize = w * h;
        int uvW = w / 2, uvH = h / 2;
        copyPlane(src, 0, w, img.getPlanes()[0], w, h);
        copyPlane(src, ySize, uvW, img.getPlanes()[1], uvW, uvH);
        copyPlane(src, ySize + uvW * uvH, uvW, img.getPlanes()[2], uvW, uvH);
    }

    private static void copyPlane(byte[] src, int srcOff, int srcRowBytes, Image.Plane plane, int w, int h) {
        ByteBuffer dst = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        for (int y = 0; y < h; y++) {
            dst.position(y * rowStride);
            if (pixelStride == 1) {
                dst.put(src, srcOff + y * srcRowBytes, w);
            } else {
                for (int x = 0; x < w; x++) {
                    dst.put(y * rowStride + x * pixelStride, src[srcOff + y * srcRowBytes + x]);
                }
            }
        }
    }
}
