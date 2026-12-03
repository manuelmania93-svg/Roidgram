package org.telegram.messenger.video;

import java.nio.ByteBuffer;

/**
 * Thin wrapper over the bundled ffmpeg software decoder (ffmpeg_video_decoder.cc).
 * Used by FfmpegFallbackConvertor when the platform MediaCodec decode path stalls.
 * The native lib is already loaded by the app, no extra loadLibrary here.
 */
public class FfmpegVideoDecoder {

    public final int width;
    public final int height;
    public final float fps;
    public final long durationUs;
    public final boolean hasAudio;
    private long handle;

    private FfmpegVideoDecoder(long handle, long[] info) {
        this.handle = handle;
        this.width = (int) info[0];
        this.height = (int) info[1];
        this.fps = info[2] / 1000f;
        this.durationUs = info[3];
        this.hasAudio = info[4] == 1;
    }

    /** outW/outH: I420 frames come out at this size (swscale). Null on failure. */
    public static FfmpegVideoDecoder open(String path, int outW, int outH) {
        long h = nativeOpen(path, outW, outH);
        if (h == 0) return null;
        long[] info = nativeInfo(h);
        if (info == null) {
            nativeClose(h);
            return null;
        }
        return new FfmpegVideoDecoder(h, info);
    }

    /** Returns pts in us, -1 at EOF, -2 on error. dst must be a direct buffer of outW*outH*3/2. */
    public long nextVideoFrame(ByteBuffer dst) {
        return nativeNextVideoFrame(handle, dst);
    }

    /** Returns bytes written (44.1 kHz stereo s16), -1 EOF, -2 error, -3 no audio stream. */
    public int nextAudioChunk(ByteBuffer dst, long[] ptsOut) {
        return nativeNextAudioChunk(handle, dst, ptsOut);
    }

    public void close() {
        if (handle != 0) {
            nativeClose(handle);
            handle = 0;
        }
    }

    private static native long nativeOpen(String path, int outW, int outH);
    private static native long[] nativeInfo(long handle);
    private static native long nativeNextVideoFrame(long handle, ByteBuffer dst);
    private static native int nativeNextAudioChunk(long handle, ByteBuffer dst, long[] ptsOut);
    private static native void nativeClose(long handle);
}
