package org.telegram.messenger.video;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Joins MP4 parts (for example the output of LosslessVideoSplitter) back into one MP4
 * WITHOUT re-encoding: samples are stream-copied and the timestamps of each part are
 * offset by the accumulated duration of the parts before it. All parts must come from
 * the same source (same track formats), which holds for one split session.
 */
public class LosslessVideoJoiner {

    public static class JoinResult {
        public boolean ok;
        public String reason;
        public long outBytes;
    }

    public interface Progress {
        void onPart(int index, int total);
    }

    public static JoinResult join(List<File> parts, File out, Progress prog) {
        JoinResult r = new JoinResult();
        if (parts == null || parts.isEmpty()) {
            r.reason = "no parts";
            return r;
        }
        if (parts.size() == 1) {
            r.reason = "only one part, nothing to join";
            return r;
        }
        MediaMuxer mux = null;
        boolean started = false;
        try {
            // track layout from the first part; every other part must match it
            MediaExtractor first = new MediaExtractor();
            MediaFormat vf, af = null;
            int vTrack, aTrack = -1;
            try {
                first.setDataSource(parts.get(0).getAbsolutePath());
                vTrack = -1;
                for (int i = 0; i < first.getTrackCount(); i++) {
                    MediaFormat f = first.getTrackFormat(i);
                    String mime = f.getString(MediaFormat.KEY_MIME);
                    if (mime == null) continue;
                    if (mime.startsWith("video/") && vTrack < 0) { vTrack = i; vf = f; }
                    else if (mime.startsWith("audio/") && aTrack < 0) { aTrack = i; af = f; }
                }
                if (vTrack < 0) {
                    r.reason = "first part has no video track";
                    return r;
                }
                vf = first.getTrackFormat(vTrack);
                if (aTrack >= 0) af = first.getTrackFormat(aTrack);
            } finally {
                first.release();
            }
            mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (vf.containsKey(MediaFormat.KEY_ROTATION)) {
                mux.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION));
            }
            int mV = mux.addTrack(vf);
            int mA = (aTrack >= 0 && af != null) ? mux.addTrack(af) : -1;
            mux.start();
            started = true;

            ByteBuffer buf = ByteBuffer.allocateDirect(16 * 1024 * 1024);
            long vOff = 0, aOff = 0;
            for (int p = 0; p < parts.size(); p++) {
                File part = parts.get(p);
                MediaExtractor ex = new MediaExtractor();
                long vDur = 0, aDur = 0;
                try {
                    ex.setDataSource(part.getAbsolutePath());
                    int pv = -1, pa = -1;
                    for (int i = 0; i < ex.getTrackCount(); i++) {
                        MediaFormat f = ex.getTrackFormat(i);
                        String mime = f.getString(MediaFormat.KEY_MIME);
                        if (mime == null) continue;
                        if (mime.startsWith("video/") && pv < 0) pv = i;
                        else if (mime.startsWith("audio/") && pa < 0) pa = i;
                    }
                    if (pv < 0 || (mA >= 0 && pa < 0)) {
                        r.reason = "part " + (p + 1) + " has a different track layout";
                        return r;
                    }
                    MediaFormat pvf = ex.getTrackFormat(pv);
                    if (pvf.containsKey(MediaFormat.KEY_DURATION)) vDur = pvf.getLong(MediaFormat.KEY_DURATION);
                    if (pa >= 0) {
                        MediaFormat paf = ex.getTrackFormat(pa);
                        if (paf.containsKey(MediaFormat.KEY_DURATION)) aDur = paf.getLong(MediaFormat.KEY_DURATION);
                    }
                    ex.selectTrack(pv);
                    if (pa >= 0 && mA >= 0) ex.selectTrack(pa);
                    boolean vDone = false, aDone = mA < 0 || pa < 0;
                    while (!vDone || !aDone) {
                        int track = ex.getSampleTrackIndex();
                        if (track < 0) break;
                        boolean isVideo = track == pv;
                        if (isVideo && vDone || !isVideo && aDone) {
                            ex.unselectTrack(track);
                            if (ex.getSampleTrackIndex() < 0) break;
                            continue;
                        }
                        long pts = ex.getSampleTime();
                        if (pts < 0) break;
                        buf.clear();
                        int n = ex.readSampleData(buf, 0);
                        if (n < 0) break;
                        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                        bi.offset = 0;
                        bi.size = n;
                        bi.presentationTimeUs = Math.max(0, pts + (isVideo ? vOff : aOff));
                        bi.flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        mux.writeSampleData(isVideo ? mV : mA, buf, bi);
                        ex.advance();
                    }
                } finally {
                    ex.release();
                }
                vOff += vDur;
                aOff += aDur;
                if (prog != null) prog.onPart(p + 1, parts.size());
            }
            mux.stop();
            mux.release();
            mux = null;
            r.outBytes = out.length();
            r.ok = r.outBytes > 0;
            if (!r.ok) r.reason = "empty output";
            return r;
        } catch (Exception e) {
            r.reason = "join failed: " + e;
            try { if (mux != null) { if (started) mux.stop(); mux.release(); } } catch (Throwable ignore) {}
            out.delete();
            return r;
        }
    }
}
