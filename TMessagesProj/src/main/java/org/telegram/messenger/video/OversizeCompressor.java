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
        Result r = new Result();
        File in = new File(src);
        r.sourceBytes = in.length();
        if (r.sourceBytes < limitBytes) {
            r.file = in;
            r.ok = true;
            return r;
        }
        long w = 0, h = 0, durMs = 0, rot = 0, origBr = 0, fps = 0;
        String vidMime = null;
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
                vidMime = mime;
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
        // Diagnostic: list every decoder for this mime (name + hardware?) in the
        // Locked transfers log, and prepare the explicit-vendor fallback chain.
        final java.util.ArrayList<String> forcedCandidates = new java.util.ArrayList<>();
        try {
            android.media.MediaCodecList mcl = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
            StringBuilder diag = new StringBuilder("Decoders for " + vidMime + ":");
            java.util.ArrayList<String> others = new java.util.ArrayList<>();
            for (android.media.MediaCodecInfo ci : mcl.getCodecInfos()) {
                if (ci.isEncoder()) continue;
                boolean supports = false;
                for (String t : ci.getSupportedTypes()) {
                    if (vidMime != null && t.equalsIgnoreCase(vidMime)) { supports = true; break; }
                }
                if (!supports) continue;
                boolean hw = android.os.Build.VERSION.SDK_INT >= 29 && ci.isHardwareAccelerated();
                diag.append(" [").append(ci.getName()).append(hw ? " hw" : " sw").append("]");
                String n = ci.getName().toLowerCase(java.util.Locale.US);
                if (n.contains("qti") || n.contains("qcom")) {
                    forcedCandidates.add(ci.getName());
                } else {
                    others.add(ci.getName());
                }
            }
            forcedCandidates.addAll(others);
            com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent(diag.toString());
        } catch (Throwable t) {
            com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("decoder inventory failed: " + t);
        }
        com.radolyn.ayugram.transfer.LockedTransferRunner.setSourceInfo(
                w + "x" + h + (fps > 0 ? "@" + fps : "") + " · " + (r.sourceBytes >> 20) + " MB · "
                + (durMs / 60000) + ":" + String.format("%02d", (durMs / 1000) % 60)
                + " -> " + limitBytes / 1000000 + " MB limit");
        // Telegram's own send flow scales every video (long edge 480..3840 by quality, HD default 1280)
        // and caps framerate. Encoding source-resolution 4K60 - above all in the software fallback -
        // runs at about a frame per second, and the oversized params are the likely hang trigger on
        // hardware encoders. Use Telegram's HD defaults: 1280 long edge, 30 fps.
        int tw = (int) w, th = (int) h;
        if (Math.max(tw, th) > 1280) {
            float sc = 1280f / Math.max(tw, th);
            tw = Math.round(tw * sc / 2) * 2;
            th = Math.round(th * sc / 2) * 2;
        }
        int tfps = (int) Math.min(fps > 0 ? fps : 30, 30);
        if (tw != (int) w || th != (int) h || tfps != (int) fps) {
            com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent(
                    "Scaling " + w + "x" + h + "@" + fps + " -> " + tw + "x" + th + "@" + tfps);
        }
        double target = limitBytes * (1.0 - MARGIN);
        int videoBps = (int) Math.max(150_000, target * 8.0 / (durMs / 1000.0) - AUDIO_BPS);
        boolean useFfmpeg = forceFfmpegDecode;
        int forcedIdx = -1; // -1 = system default decoder; >= 0 = forcedCandidates[forcedIdx]
        MediaCodecVideoConvertor.forcedDecoderName = null;
        final int[] milestones = {5, 15, 30};
        for (int attempt = 1; attempt <= 3; attempt++) {
            r.attempts = attempt;
            r.lastBitrate = videoBps;
            if (out.exists()) out.delete();
            com.radolyn.ayugram.transfer.LockedTransferRunner.setCompressionWatch(out, attempt, videoBps);
            com.radolyn.ayugram.transfer.LockedTransferRunner.resetFrameStats(durMs);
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
                    FfmpegFallbackConvertor.convert(src, out, tw, th, tfps, (int) rot, videoBps, AUDIO_BPS, durMs * 1000L, cb);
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
                final boolean[] milestoneHit = new boolean[milestones.length];
                MediaController.VideoConvertorListener cb = new MediaController.VideoConvertorListener() {
                    @Override public boolean checkConversionCanceled() {
                        long elapsed = System.currentTimeMillis() - com.radolyn.ayugram.transfer.LockedTransferRunner.getStatsStartedAt();
                        for (int mi = 0; mi < milestones.length; mi++) {
                            if (!milestoneHit[mi] && elapsed >= milestones[mi] * 1000L) {
                                milestoneHit[mi] = true;
                                long df = com.radolyn.ayugram.transfer.LockedTransferRunner.getDecodedFrames();
                                com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("decode " + (df * 1000L / Math.max(1, elapsed))
                                        + " fps after " + milestones[mi] + " s (decoder " + MediaCodecVideoConvertor.lastDecoderName + ")");
                            }
                        }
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
                info.originalDuration = durMs;
                // swap result dims like MediaController does for rotated sources
                int rw = info.resultWidth, rh = info.resultHeight;
                if (rot == 90 || rot == 270) { int t = rw; rw = rh; rh = t; }
                MediaCodecVideoConvertor.ConvertVideoParams p = MediaCodecVideoConvertor.ConvertVideoParams.of(
                        src, out, 0, (int) rot, false,
                        (int) w, (int) h, rw, rh,
                        info.framerate, videoBps, (int) origBr,
                        -1, -1, -1,
                        true, durMs, cb, info);
                p.forceCbr = true;
                try {
                    error = new MediaCodecVideoConvertor().convertVideo(p);
                } catch (Throwable t) {
                    error = true;
                }
                if (stalled[0]) {
                    if (forcedIdx + 1 < forcedCandidates.size()) {
                        forcedIdx++;
                        MediaCodecVideoConvertor.forcedDecoderName = forcedCandidates.get(forcedIdx);
                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Decoder stalled, trying " + MediaCodecVideoConvertor.forcedDecoderName);
                    } else {
                        MediaCodecVideoConvertor.forcedDecoderName = null;
                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Decoder stalled, built-in ffmpeg takes over");
                        useFfmpeg = true;
                    }
                    attempt--;
                    continue;
                }
                if (error && forcedIdx >= 0) {
                    // Forced decoder could not run this stream at all: advance the chain.
                    if (forcedIdx + 1 < forcedCandidates.size()) {
                        forcedIdx++;
                        MediaCodecVideoConvertor.forcedDecoderName = forcedCandidates.get(forcedIdx);
                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Decoder failed on this stream, trying " + MediaCodecVideoConvertor.forcedDecoderName);
                    } else {
                        MediaCodecVideoConvertor.forcedDecoderName = null;
                        useFfmpeg = true;
                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Decoder failed on this stream, built-in ffmpeg takes over");
                    }
                    attempt--;
                    continue;
                }
            }
            r.converted = true;
            r.outBytes = out.length();
            com.radolyn.ayugram.transfer.LockedTransferRunner.setStage("Encoder returned (error=" + error + "), output " + (r.outBytes >> 20) + " MB, limit " + (limitBytes >> 20) + " MB");
            if (!(!error && r.outBytes > 0 && r.outBytes < limitBytes) && attempt == 1) {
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
        r.reason = r.reason != null ? r.reason : "output " + r.outBytes + " not under limit " + limitBytes;
        return r;
    }
}
