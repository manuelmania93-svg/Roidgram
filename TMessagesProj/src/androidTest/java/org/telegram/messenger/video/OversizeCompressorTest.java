package org.telegram.messenger.video;

import static org.junit.Assert.assertTrue;

import androidx.test.platform.app.InstrumentationRegistry;
import android.content.Context;

import org.junit.Test;

import java.io.File;
import java.io.FileWriter;

/** Scaled-down prototype check. The cap is a test stand-in, NOT the real 2 GB limit. */
public class OversizeCompressorTest {
    @Test
    public void compressesUnderCap() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = c.getExternalFilesDir(null);
        String src = new File(dir, "sample.mp4").getAbsolutePath();
        long cap = Long.parseLong(InstrumentationRegistry.getArguments().getString("cap", "20000000"));
        File out = new File(dir, "oversize-out.mp4");
        long t = System.currentTimeMillis();
        OversizeCompressor.Result r = OversizeCompressor.compress(src, out, cap);
        try (FileWriter w = new FileWriter(new File(dir, "oversize-report.txt"))) {
            w.write("cap=" + cap + " source=" + r.sourceBytes + " out=" + r.outBytes + " ok=" + r.ok
                    + " converted=" + r.converted + " attempts=" + r.attempts + " bitrate=" + r.lastBitrate
                    + " ms=" + (System.currentTimeMillis() - t) + " reason=" + r.reason + "\n");
        }
        assertTrue(r.ok);
    }

    /** Telegram scales sends down; a 1080p60 source must come out at 1280 long edge, never source size. */
    @Test
    public void downscalesLikeTelegram() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = c.getExternalFilesDir(null);
        String src = new File(dir, "sample2.mp4").getAbsolutePath();
        long cap = Long.parseLong(InstrumentationRegistry.getArguments().getString("cap", "20000000"));
        File out = new File(dir, "oversize-out-downscale.mp4");
        long t = System.currentTimeMillis();
        OversizeCompressor.Result r = OversizeCompressor.compress(src, out, cap);
        int ow = 0, oh = 0;
        if (r.ok) {
            android.media.MediaMetadataRetriever m = new android.media.MediaMetadataRetriever();
            try {
                m.setDataSource(out.getAbsolutePath());
                ow = Integer.parseInt(m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                oh = Integer.parseInt(m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            } finally {
                m.release();
            }
        }
        try (FileWriter w = new FileWriter(new File(dir, "oversize-report-downscale.txt"))) {
            w.write("cap=" + cap + " source=" + r.sourceBytes + " out=" + r.outBytes + " ok=" + r.ok
                    + " converted=" + r.converted + " attempts=" + r.attempts + " bitrate=" + r.lastBitrate
                    + " ms=" + (System.currentTimeMillis() - t) + " outWidth=" + ow + " outHeight=" + oh
                    + " reason=" + r.reason + "\n");
        }
        assertTrue("conversion must succeed", r.ok);
        assertTrue("long edge must be capped at 1280 like Telegram, was " + ow + "x" + oh,
                Math.max(ow, oh) <= 1280 && ow > 0);
    }

    /** Lossless split: an oversized file becomes standalone parts under the cap without re-encoding. */
    @Test
    public void splitsLosslesslyUnderCap() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = c.getExternalFilesDir(null);
        String src = new File(dir, "sample2.mp4").getAbsolutePath();
        long cap = 30_000_000L;
        long t = System.currentTimeMillis();
        org.telegram.messenger.video.LosslessVideoSplitter.SplitResult sr =
                org.telegram.messenger.video.LosslessVideoSplitter.split(src, dir, cap);
        long totalDurMs = 0;
        int oversized = 0;
        if (sr.ok) {
            for (File part : sr.parts) {
                if (part.length() >= cap) oversized++;
                android.media.MediaMetadataRetriever m = new android.media.MediaMetadataRetriever();
                try {
                    m.setDataSource(part.getAbsolutePath());
                    String d = m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (d != null) totalDurMs += Long.parseLong(d);
                } finally {
                    m.release();
                }
            }
        }
        try (FileWriter w = new FileWriter(new File(dir, "oversize-report-split.txt"))) {
            w.write("cap=" + cap + " ok=" + sr.ok + " parts=" + sr.parts.size()
                    + " oversized=" + oversized + " totalDurMs=" + totalDurMs
                    + " ms=" + (System.currentTimeMillis() - t) + " reason=" + sr.reason + "\n");
        }
        assertTrue("split must succeed: " + sr.reason, sr.ok);
        assertTrue("need at least 2 parts, got " + sr.parts.size(), sr.parts.size() >= 2);
        assertTrue("every part must be under the cap", oversized == 0);
        assertTrue("parts must cover the ~20 s source, got " + totalDurMs + " ms",
                totalDurMs > 16_000 && totalDurMs < 26_000);
        for (File part : sr.parts) part.delete();
    }

    /** The built-in ffmpeg decode path must convert on its own (used when the platform decoder stalls). */
    @Test
    public void fallsBackToFfmpegDecode() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = c.getExternalFilesDir(null);
        String src = new File(dir, "sample2.mp4").getAbsolutePath();
        long cap = Long.parseLong(InstrumentationRegistry.getArguments().getString("cap", "20000000"));
        File out = new File(dir, "oversize-out-ffmpeg.mp4");
        OversizeCompressor.forceFfmpegDecode = true;
        long t = System.currentTimeMillis();
        OversizeCompressor.Result r;
        try {
            r = OversizeCompressor.compress(src, out, cap);
        } finally {
            OversizeCompressor.forceFfmpegDecode = false;
        }
        int ow = 0, oh = 0;
        if (r.ok) {
            android.media.MediaMetadataRetriever m = new android.media.MediaMetadataRetriever();
            try {
                m.setDataSource(out.getAbsolutePath());
                ow = Integer.parseInt(m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                oh = Integer.parseInt(m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            } finally {
                m.release();
            }
        }
        try (FileWriter w = new FileWriter(new File(dir, "oversize-report-ffmpeg.txt"))) {
            w.write("cap=" + cap + " source=" + r.sourceBytes + " out=" + r.outBytes + " ok=" + r.ok
                    + " converted=" + r.converted + " attempts=" + r.attempts + " bitrate=" + r.lastBitrate
                    + " ms=" + (System.currentTimeMillis() - t) + " outWidth=" + ow + " outHeight=" + oh
                    + " reason=" + r.reason + "\n");
        }
        assertTrue("ffmpeg decode path must convert", r.ok);
        assertTrue("ffmpeg path must scale to the 1280 long edge, was " + ow + "x" + oh,
                Math.max(ow, oh) <= 1280 && ow > 0);
    }

    /** The default encoder is excluded, as after a zero-frame hang: another encoder must finish the job. */
    @Test
    public void fallsBackToAnotherEncoder() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.media.MediaCodec def = android.media.MediaCodec.createEncoderByType("video/avc");
        String defaultName = def.getName();
        def.release();
        MediaCodecVideoConvertor.excludedAvcEncoders.add(defaultName);
        try {
            File dir = c.getExternalFilesDir(null);
            String src = new File(dir, "sample.mp4").getAbsolutePath();
            long cap = Long.parseLong(InstrumentationRegistry.getArguments().getString("cap", "20000000"));
            File out = new File(dir, "oversize-out-fallback.mp4");
            long t = System.currentTimeMillis();
            OversizeCompressor.Result r = OversizeCompressor.compress(src, out, cap);
            try (FileWriter w = new FileWriter(new File(dir, "oversize-report-fallback.txt"))) {
                w.write("excluded=" + defaultName + " cap=" + cap + " source=" + r.sourceBytes + " out=" + r.outBytes
                        + " ok=" + r.ok + " converted=" + r.converted + " attempts=" + r.attempts
                        + " bitrate=" + r.lastBitrate + " ms=" + (System.currentTimeMillis() - t)
                        + " reason=" + r.reason + "\n");
            }
            assertTrue("conversion with excluded default encoder must still succeed", r.ok);
        } finally {
            MediaCodecVideoConvertor.excludedAvcEncoders.remove(defaultName);
        }
    }
}
