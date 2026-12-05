package org.telegram.messenger.video;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;

import org.telegram.messenger.MediaController;
import org.telegram.messenger.VideoEditedInfo;

import java.io.File;

/**
 * PROTOTYPE. Shrinks one video into one MP4 under an upload limit using the app's own
 * MediaCodec converter. Below-limit originals are returned untouched. The size is always
 * measured on the finished file, never trusted from the estimate.
 */
public class OversizeCompressor {

    public static final double MARGIN = 0.07;
    public static final int AUDIO_BPS = 128_000;

    /** Test hook: skip the MediaCodec decode path and use the ffmpeg fallback directly. */
    public static volatile boolean forceFfmpegDecode = false;

    public static class Result {
        public boolean converted;
        public boolean ok;
        public File file;
        public long sourceBytes;
        public long outBytes;
        public int attempts;
        public int lastBitrate;
        public String reason;
    }

    /** limitBytes: the account's upload limit (FileLoader.DEFAULT_MAX_FILE_SIZE, x2 premium). */
    public static Result compress(String src, File out, long limitBytes) {
        return compressInternal(src, out, limitBytes, 0, -1, false);
    }

    /**
     * Custom cut, Exact mode: re-encodes only [startUs, endUs) (endUs<=0 = to the end),
     * targeting the upload limit for the RANGE's duration. Hits the chosen times to the
     * frame (no keyframe snapping), but takes about as long as the range itself.
     */
    public static Result compressRange(String src, File out, long limitBytes, long startUs, long endUs) {
        return compressInternal(src, out, limitBytes, Math.max(0, startUs), endUs, false);
    }

    /**
     * Player scissors, Exact mode: re-encodes only [startUs, endUs) at ORIGINAL
     * resolution and frame rate, with a bitrate close to the source (x1.4 headroom
     * for H.264 out of efficient sources, capped at 60 Mbps). Refuses with a clear
     * reason when no H.264 encoder on the phone can do the source size/rate - it
     * NEVER downscales silently.
     */
    public static Result compressRangeOriginalQuality(String src, File out, long startUs, long endUs) {
        return compressInternal(src, out, 0, Math.max(0, startUs), endUs, true);
    }

    private static Result compressInternal(String src, File out, long limitBytes, long startUs, long endUs, boolean keepSourceQuality) {
        Result r = new Result();
        File in = new File(src);
        r.sourceBytes = in.length();
        if (r.sourceBytes < limitBytes && startUs <= 0 && endUs <= 0) {
            r.file = in;
            r.ok = true;
            return r;
        }
        long w = 0, h = 0, durMs = 0, rot = 0, origBr = 0, fps = 0;
        // Probe with MediaExtractor (fast header read). MediaMetadataRetriever was observed
        // sitting tens of seconds on a multi-GB 4K source before the first frame existed.
        com.radolyn.ayugram.transfer.LockedTransferRunner.setStage("Reading video info...");
        android.media.MediaExtractor probe = new android.media.MediaExtractor();
        try {
            probe.setDataSource(src);
            for (int i = 0; i < probe.getTrackCount(); i++) {
                android.media.MediaFormat mf = probe.getTrackFormat(i);
                String mime = mf.getString(android.media.MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) {
                    continue;
                }
                if (mf.containsKey(android.media.MediaFormat.KEY_WIDTH)) w = mf.getInteger(android.media.MediaFormat.KEY_WIDTH);
                if (mf.containsKey(android.media.MediaFormat.KEY_HEIGHT)) h = mf.getInteger(android.media.MediaFormat.KEY_HEIGHT);
                if (mf.containsKey(android.media.MediaFormat.KEY_DURATION)) durMs = mf.getLong(android.media.MediaFormat.KEY_DURATION) / 1000L;
                if (mf.containsKey(android.media.MediaFormat.KEY_ROTATION)) rot = mf.getInteger(android.media.MediaFormat.KEY_ROTATION);
                if (mf.containsKey(android.media.MediaFormat.KEY_BIT_RATE)) origBr = mf.getInteger(android.media.MediaFormat.KEY_BIT_RATE);
                if (mf.containsKey(android.media.MediaFormat.KEY_FRAME_RATE)) fps = mf.getInteger(android.media.MediaFormat.KEY_FRAME_RATE);
                break;
            }
        } catch (Throwable t) {
            r.reason = "probe failed: " + t;
            return r;
        } finally {
            probe.release();
        }
        if (durMs <= 0) {
            r.reason = "no duration";
            return r;
        }
        // Effective range for a custom cut (Exact mode): the bitrate target and the
        // progress bar use the range's duration, not the whole video's.
        long fullDurUs = durMs * 1000L;
        long rangeStartUs = Math.max(0, Math.min(startUs, fullDurUs - 1));
        long rangeEndUs = endUs > 0 ? Math.min(endUs, fullDurUs) : fullDurUs;
        if (rangeEndUs - rangeStartUs < 500_000L) {
            r.reason = "cut range too short or start beyond the video length";
            return r;
        }
        long effDurMs = (rangeEndUs - rangeStartUs) / 1000L;
        boolean trimming = rangeStartUs > 0 || rangeEndUs < fullDurUs;
        com.radolyn.ayugram.transfer.LockedTransferRunner.setSourceInfo(
                w + "x" + h + (fps > 0 ? "@" + fps : "") + " · " + (r.sourceBytes >> 20) + " MB · "
                + (durMs / 60000) + ":" + String.format("%02d", (durMs / 1000) % 60)
                + (limitBytes > 0 ? " -> " + limitBytes / 1000000 + " MB limit" : " -> original quality"));
        int tw = (int) w, th = (int) h;
        int tfps;
        int videoBps;
        if (keepSourceQuality) {
            // Player scissors Exact: keep the source resolution, frame rate and near-source
            // bitrate. H.264 needs roughly 1.4x the bits of an efficient (HEVC/AV1) source
            // for the same visual quality. Never silently downscale: refuse instead.
            tfps = (int) (fps > 0 ? fps : 30);
            videoBps = origBr > 0 ? (int) Math.min(60_000_000L, Math.max(6_000_000L, (long) (origBr * 1.4))) : 20_000_000;
            int cw = rot == 90 || rot == 270 ? th : tw;
            int ch = rot == 90 || rot == 270 ? tw : th;
            if (!encoderSupports(cw, ch, tfps)) {
                r.reason = "source is " + w + "x" + h + (fps > 0 ? "@" + fps : "")
                        + " - no H.264 encoder on this phone can do that at original quality."
                        + " Not downscaled. Use Fast (lossless, original quality) instead.";
                return r;
            }
            // Success check limit follows from the chosen bitrate, with headroom.
            limitBytes = (long) ((videoBps + AUDIO_BPS) / 8.0 * (effDurMs / 1000.0) * 1.15);
        } else {
            // Telegram's own send flow scales every video (long edge 480..3840 by quality, HD default 1280)
            // and caps framerate. Encoding source-resolution 4K60 - above all in the software fallback -
            // runs at about a frame per second, and the oversized params are the likely hang trigger on
            // hardware encoders. Use Telegram's HD defaults: 1280 long edge, 30 fps.
            if (Math.max(tw, th) > 1280) {
                float sc = 1280f / Math.max(tw, th);
                tw = Math.round(tw * sc / 2) * 2;
                th = Math.round(th * sc / 2) * 2;
            }
            tfps = (int) Math.min(fps > 0 ? fps : 30, 30);
            if (tw != (int) w || th != (int) h || tfps != (int) fps) {
                com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent(
                        "Scaling " + w + "x" + h + "@" + fps + " -> " + tw + "x" + th + "@" + tfps);
            }
            double target = limitBytes * (1.0 - MARGIN);
            videoBps = (int) Math.max(150_000, target * 8.0 / (effDurMs / 1000.0) - AUDIO_BPS);
        }
        boolean useFfmpeg = forceFfmpegDecode;
        int maxAttempts = keepSourceQuality ? 1 : 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            r.attempts = attempt;
            r.lastBitrate = videoBps;
            if (out.exists()) out.delete();
            com.radolyn.ayugram.transfer.LockedTransferRunner.setCompressionWatch(out, attempt, videoBps);
            com.radolyn.ayugram.transfer.LockedTransferRunner.resetFrameStats(effDurMs);
            boolean error;
            if (useFfmpeg) {
                // Built-in ffmpeg decode path for sources the platform decoder stalls on.
                // tw/th are the stored-orientation target dims; the muxer gets the rotation hint.
                com.radolyn.ayugram.transfer.LockedTransferRunner.setChosenPath("ffmpeg software decode + MediaCodec encode (platform decoder stalled)");
                com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Decoding with built-in ffmpeg");
                MediaController.VideoConvertorListener cb = new MediaController.VideoConvertorListener() {
                    @Override public boolean checkConversionCanceled() { return false; }
                    @Override public void didWriteData(long availableSize, float progress) {}
                };
                try {
                    FfmpegFallbackConvertor.convert(src, out, tw, th, tfps, (int) rot, videoBps, AUDIO_BPS, effDurMs * 1000L, cb, rangeStartUs, trimming ? rangeEndUs : -1);
                    error = false;
                } catch (Throwable t) {
                    error = true;
                    r.reason = "ffmpeg path: " + t;
                }
            } else {
                // MediaCodec path with a decode-rate watchdog: the encoder watchdog cannot help when
                // the loop starves upstream waiting for decoder frames (observed: 25 frames in 64 s
                // on a Red Magic 4K60 HEVC source). Under ~2 decoded fps after a 12 s grace the
                // attempt is canceled and the ffmpeg decode path takes over. A healthy hardware
                // decoder produces frames within 2-3 s, so 12 s wastes no real progress.
                com.radolyn.ayugram.transfer.LockedTransferRunner.setChosenPath("MediaCodec hardware decode + encode");
                final boolean[] stalled = {false};
                MediaController.VideoConvertorListener cb = new MediaController.VideoConvertorListener() {
                    @Override public boolean checkConversionCanceled() {
                        long elapsed = System.currentTimeMillis() - com.radolyn.ayugram.transfer.LockedTransferRunner.getStatsStartedAt();
                        if (elapsed > 12_000 && com.radolyn.ayugram.transfer.LockedTransferRunner.getDecodedFrames() < (elapsed / 1000) * 2) {
                            stalled[0] = true;
                            return true;
                        }
                        return false;
                    }
                    @Override public void didWriteData(long availableSize, float progress) { com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Muxer flush " + (availableSize >> 20) + " MB"); }
                };
                VideoEditedInfo info = new VideoEditedInfo();
                info.originalPath = src;
                info.originalWidth = (int) w;
                info.originalHeight = (int) h;
                info.resultWidth = tw;
                info.resultHeight = th;
                info.rotationValue = (int) rot;
                info.framerate = tfps;
                info.bitrate = videoBps;
                info.originalBitrate = (int) origBr;
                info.originalDuration = effDurMs;
                if (trimming) {
                    info.startTime = rangeStartUs;
                    info.endTime = rangeEndUs;
                    info.estimatedDuration = effDurMs;
                }
                // swap result dims like MediaController does for rotated sources
                int rw = info.resultWidth, rh = info.resultHeight;
                if (rot == 90 || rot == 270) { int t = rw; rw = rh; rh = t; }
                MediaCodecVideoConvertor.ConvertVideoParams p = MediaCodecVideoConvertor.ConvertVideoParams.of(
                        src, out, 0, (int) rot, false,
                        (int) w, (int) h, rw, rh,
                        info.framerate, videoBps, (int) origBr,
                        rangeStartUs > 0 ? rangeStartUs : -1, trimming ? rangeEndUs : -1, -1,
                        true, effDurMs, cb, info);
                p.forceCbr = true;
                try {
                    error = new MediaCodecVideoConvertor().convertVideo(p);
                } catch (Throwable t) {
                    error = true;
                }
                if (stalled[0]) {
                    com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Decoder stalled, built-in ffmpeg takes over");
                    useFfmpeg = true;
                    attempt--;
                    continue;
                }
            }
            r.converted = true;
            r.outBytes = out.length();
            com.radolyn.ayugram.transfer.LockedTransferRunner.setStage("Encoder returned (error=" + error + "), output " + (r.outBytes >> 20) + " MB, limit " + (limitBytes >> 20) + " MB");
            if (!keepSourceQuality && !(!error && r.outBytes > 0 && r.outBytes < limitBytes) && attempt == 1) {
                final String why = "Output " + (r.outBytes >> 20) + " MB is over the limit or failed (error=" + error + "). Retrying once at lower quality.";
                AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(ApplicationLoader.applicationContext, why, android.widget.Toast.LENGTH_LONG).show());
            }
            if (!error && r.outBytes > 0 && r.outBytes < limitBytes) {
                r.file = out;
                r.ok = true;
                return r;
            }
            videoBps = (int) (videoBps * 0.85);
        }
        r.reason = r.reason != null ? r.reason : (keepSourceQuality ? "encode failed (error or empty output) at original quality" : "output " + r.outBytes + " not under limit " + limitBytes);
        return r;
    }

    /** True when any H.264 encoder on this phone supports the size and frame rate. */
    private static boolean encoderSupports(int w, int h, int frameRate) {
        try {
            for (android.media.MediaCodecInfo ci : new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!ci.isEncoder()) {
                    continue;
                }
                boolean avc = false;
                for (String t : ci.getSupportedTypes()) {
                    if (t.equalsIgnoreCase("video/avc")) {
                        avc = true;
                        break;
                    }
                }
                if (!avc) {
                    continue;
                }
                android.media.MediaCodecInfo.VideoCapabilities vc;
                try {
                    vc = ci.getCapabilitiesForType("video/avc").getVideoCapabilities();
                } catch (Throwable t) {
                    continue;
                }
                if (vc == null) {
                    continue;
                }
                try {
                    if (!vc.isSizeSupported(w, h)) {
                        continue;
                    }
                    if (frameRate > 0 && !vc.areSizeAndRateSupported(w, h, frameRate)) {
                        continue;
                    }
                } catch (Throwable t) {
                    continue;
                }
                return true;
            }
        } catch (Throwable t) {
            org.telegram.messenger.FileLog.e(t);
        }
        return false;
    }
}
