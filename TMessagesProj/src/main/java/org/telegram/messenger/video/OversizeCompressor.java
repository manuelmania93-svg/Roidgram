package org.telegram.messenger.video;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import android.media.MediaMetadataRetriever;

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
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        try {
            m.setDataSource(src);
            w = Long.parseLong(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            h = Long.parseLong(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            durMs = Long.parseLong(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            String rs = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            rot = rs == null ? 0 : Long.parseLong(rs);
            String bs = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
            origBr = bs == null ? 0 : Long.parseLong(bs);
            String fs = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);
            fps = fs == null ? 0 : (long) Float.parseFloat(fs);
        } catch (Throwable t) {
            r.reason = "probe failed: " + t;
            return r;
        } finally {
            try { m.release(); } catch (Throwable ignore) {}
        }
        if (durMs <= 0) {
            r.reason = "no duration";
            return r;
        }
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
        for (int attempt = 1; attempt <= 2; attempt++) {
            r.attempts = attempt;
            r.lastBitrate = videoBps;
            if (out.exists()) out.delete();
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
            MediaController.VideoConvertorListener cb = new MediaController.VideoConvertorListener() {
                @Override public boolean checkConversionCanceled() { return false; }
                @Override public void didWriteData(long availableSize, float progress) { com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Muxer flush " + (availableSize >> 20) + " MB"); }
            };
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
            com.radolyn.ayugram.transfer.LockedTransferRunner.setCompressionWatch(out, attempt, videoBps);
            com.radolyn.ayugram.transfer.LockedTransferRunner.resetFrameStats(durMs);
            boolean error = new MediaCodecVideoConvertor().convertVideo(p);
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
        r.reason = "output " + r.outBytes + " not under limit " + limitBytes;
        return r;
    }
}
