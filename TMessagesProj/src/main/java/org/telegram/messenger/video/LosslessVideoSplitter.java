package org.telegram.messenger.video;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Splits an oversized video into standalone MP4 parts under the upload limit WITHOUT
 * re-encoding: samples are stream-copied and parts are cut at keyframes. Pure I/O speed
 * (minutes for a multi-GB source), quality untouched. This is the fast answer for huge
 * sources (e.g. a 106-minute 4K recording) where any re-encode would take hours.
 *
 * Two passes: first the video track is scanned for sync-sample timestamps, and part
 * boundaries are chosen greedily by a time budget derived from the average bitrate
 * (camera files are near-CBR; a safety margin covers VBR wobble). Then each part is
 * remuxed with its pts rebased to zero.
 */
public class LosslessVideoSplitter {

    public static class SplitResult {
        public boolean ok;
        public String reason;
        public List<File> parts = new ArrayList<>();
    }

    private static final double MARGIN = 0.12;

    /** ok=false (with reason) when the file does not need splitting or cannot be split. */
    public static SplitResult split(String src, File outDir, long limitBytes) {
        com.radolyn.ayugram.transfer.LockedTransferRunner.setSplitMode(true);
        SplitResult r = new SplitResult();
        File in = new File(src);
        long fileLen = in.length();
        if (fileLen < limitBytes) {
            r.reason = "under limit";
            return r;
        }
        MediaExtractor probe = new MediaExtractor();
        int vTrack = -1, aTrack = -1;
        long durationUs = 0;
        int rotation = 0;
        try {
            probe.setDataSource(src);
            for (int i = 0; i < probe.getTrackCount(); i++) {
                MediaFormat f = probe.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/") && vTrack < 0) vTrack = i;
                else if (mime.startsWith("audio/") && aTrack < 0) aTrack = i;
            }
            if (vTrack < 0) {
                r.reason = "no video track";
                return r;
            }
            MediaFormat vf = probe.getTrackFormat(vTrack);
            if (vf.containsKey(MediaFormat.KEY_DURATION)) {
                durationUs = vf.getLong(MediaFormat.KEY_DURATION);
            }
            if (durationUs <= 0) {
                r.reason = "no duration";
                return r;
            }
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(src);
                String rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                rotation = rot == null ? 0 : Integer.parseInt(rot);
            } catch (Throwable ignore) {
            } finally {
                try { mmr.release(); } catch (Throwable ignore) {}
            }

            // sync-sample index of the video track
            probe.selectTrack(vTrack);
            ArrayList<Long> syncs = new ArrayList<>();
            int scanned = 0;
            long indexStartAt = System.currentTimeMillis();
            while (true) {
                long t = probe.getSampleTime();
                if (t < 0) break;
                if ((probe.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    syncs.add(t);
                }
                if ((++scanned & 0x3FF) == 0 && t > 0) {
                    long el = System.currentTimeMillis() - indexStartAt;
                    long eta = (el * Math.max(0, durationUs - t) / t) / 1000;
                    com.radolyn.ayugram.transfer.LockedTransferRunner.noteSplitIndex(
                            (int) Math.min(99, t * 100 / durationUs), eta);
                }
                if (!probe.advance()) break;
            }
            if (syncs.isEmpty()) {
                r.reason = "no keyframes";
                return r;
            }

            // greedy time-budget boundaries at keyframes
            double bytesPerUs = (double) fileLen / (double) durationUs;
            long budgetUs = (long) (limitBytes * (1.0 - MARGIN) / bytesPerUs);
            ArrayList<long[]> ranges = new ArrayList<>(); // [startUs, endUs), endUs=-1 for last
            long start = 0;
            while (start < durationUs) {
                long best = -1;
                for (long s : syncs) {
                    if (s <= start) continue;
                    if (s - start <= budgetUs) best = s;
                    else break;
                }
                if (best < 0) {
                    // no keyframe inside the budget: take the next keyframe even if over
                    for (long s : syncs) {
                        if (s > start) { best = s; break; }
                    }
                    if (best < 0) break; // tail until EOF
                }
                ranges.add(new long[]{start, best});
                start = best;
            }
            if (!ranges.isEmpty()) {
                ranges.get(ranges.size() - 1)[1] = -1;
            }
            if (ranges.size() < 2) {
                r.reason = "does not split (single huge GOP or small file)";
                return r;
            }

            long writeStartAt = System.currentTimeMillis();
            for (int p = 0; p < ranges.size(); p++) {
                long pStart = ranges.get(p)[0];
                long pEnd = ranges.get(p)[1];
                File part = new File(outDir, in.getName().replaceFirst("(\\.[^.]*)?$", "")
                        + "_part" + (p + 1) + "of" + ranges.size() + ".mp4");
                if (!remuxRange(src, part, vTrack, aTrack, pStart, pEnd, rotation, durationUs, writeStartAt)) {
                    r.reason = "remux failed at part " + (p + 1);
                    for (File f : r.parts) f.delete();
                    part.delete();
                    r.parts.clear();
                    return r;
                }
                r.parts.add(part);
                com.radolyn.ayugram.transfer.LockedTransferRunner.noteSplitPart(p + 1, ranges.size(), part.length());
            }
            r.ok = true;
            return r;
        } catch (Exception e) {
            r.reason = "split failed: " + e;
            for (File f : r.parts) f.delete();
            r.parts.clear();
            return r;
        } finally {
            probe.release();
            com.radolyn.ayugram.transfer.LockedTransferRunner.setSplitMode(false);
        }
    }

    /** Copies samples in [startUs, endUs) (endUs<0 = EOF) into a fresh MP4, pts rebased to 0. */
    private static boolean remuxRange(String src, File out, int vTrack, int aTrack,
                                      long startUs, long endUs, int rotation,
                                      long totalDurationUs, long writeStartAt) {
        MediaExtractor ex = new MediaExtractor();
        MediaMuxer mux = null;
        boolean started = false;
        try {
            ex.setDataSource(src);
            MediaFormat vf = ex.getTrackFormat(vTrack);
            ex.selectTrack(vTrack);
            if (aTrack >= 0) ex.selectTrack(aTrack);
            mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 90 || rotation == 180 || rotation == 270) {
                mux.setOrientationHint(rotation);
            }
            int mV = mux.addTrack(vf);
            int mA = aTrack >= 0 ? mux.addTrack(ex.getTrackFormat(aTrack)) : -1;
            mux.start();
            started = true;

            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocateDirect(16 * 1024 * 1024);
            boolean vDone = false, aDone = aTrack < 0;
            long maxPts = startUs;
            int progCount = 0;
            while (!vDone || !aDone) {
                int track = ex.getSampleTrackIndex();
                long pts = ex.getSampleTime();
                if (track < 0 || pts < 0) break;
                if (pts > maxPts) {
                    maxPts = pts;
                    if ((++progCount & 0x3FF) == 0) {
                        long el = System.currentTimeMillis() - writeStartAt;
                        long eta = (el * Math.max(0, totalDurationUs - maxPts) / maxPts) / 1000;
                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteSplitWrite(
                                (int) Math.min(99, maxPts * 100 / totalDurationUs), eta);
                    }
                }
                boolean isVideo = track == vTrack;
                // stop a track once it reaches the boundary (audio may run 100 ms over)
                long limit = isVideo ? endUs : (endUs < 0 ? -1 : endUs + 100_000);
                if (endUs >= 0 && pts >= limit) {
                    if (isVideo) vDone = true; else aDone = true;
                    ex.unselectTrack(track);
                    continue;
                }
                buf.clear();
                int n = ex.readSampleData(buf, 0);
                if (n < 0) break;
                android.media.MediaCodec.BufferInfo bi = new android.media.MediaCodec.BufferInfo();
                bi.offset = 0;
                bi.size = n;
                bi.presentationTimeUs = Math.max(0, pts - startUs);
                bi.flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                mux.writeSampleData(isVideo ? mV : mA, buf, bi);
                ex.advance();
            }
            mux.stop();
            mux.release();
            mux = null;
            ex.release();
            return out.length() > 0;
        } catch (Exception e) {
            try { ex.release(); } catch (Throwable ignore) {}
            if (mux != null) {
                try { if (started) mux.stop(); mux.release(); } catch (Throwable ignore) {}
            }
            return false;
        }
    }
}
