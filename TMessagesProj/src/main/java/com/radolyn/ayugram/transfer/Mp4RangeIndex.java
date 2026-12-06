package com.radolyn.ayugram.transfer;

import java.util.ArrayList;

/**
 * Minimal MP4 (ISO BMFF) sample-table reader used by the range cut download.
 * Parses only what a cut needs: per-track timescale, stts (sample -> time),
 * stss (sync samples), stsc/stsz/stco/co64 (sample -> byte position).
 * Pure Java, works on byte windows fetched by offset, never on the whole file.
 * Anything unexpected (stsz2, compressed moov, missing tables) fails the parse,
 * which makes the caller fall back to a normal full download.
 */
public class Mp4RangeIndex {

    public static class Track {
        public boolean video;
        public int timescale;
        public long[] sttsCount;
        public long[] sttsDelta;
        public int[] stss;            // 1-based sample numbers, null = every sample is a sync sample
        public long[] chunkOffsets;   // 0-based chunk index -> absolute byte offset
        public int[] stscFirstChunk;  // 1-based
        public int[] stscSamplesPerChunk;
        public long constantSampleSize; // > 0 when stsz says all samples share one size
        public long[] sampleSizes;      // per-sample sizes when not constant
        public long sampleCount;

        public int sampleAtOrBefore(long timeUnits) {
            long t = 0;
            long sample = 0;
            for (int i = 0; i < sttsCount.length; i++) {
                long runSamples = sttsCount[i];
                long runLen = runSamples * sttsDelta[i];
                if (t + runLen > timeUnits) {
                    long in = sttsDelta[i] > 0 ? (timeUnits - t) / sttsDelta[i] : 0;
                    long s = sample + in;
                    return (int) Math.min(s, sampleCount - 1);
                }
                t += runLen;
                sample += runSamples;
            }
            return (int) Math.max(0, sampleCount - 1);
        }

        public long timeOfSampleUs(int sampleIndex) {
            long t = 0;
            long sample = 0;
            for (int i = 0; i < sttsCount.length; i++) {
                long runSamples = sttsCount[i];
                if (sample + runSamples > sampleIndex) {
                    t += (sampleIndex - sample) * sttsDelta[i];
                    break;
                }
                t += runSamples * sttsDelta[i];
                sample += runSamples;
            }
            return timescale > 0 ? t * 1000000L / timescale : 0;
        }

        public int prevSyncSample(int sampleIndex) {
            if (stss == null) {
                return sampleIndex;
            }
            int best = 0;
            for (int s : stss) {
                if (s - 1 <= sampleIndex) {
                    best = s - 1;
                } else {
                    break;
                }
            }
            return best;
        }

        public int chunkOfSample(int sampleIndex) {
            long sample = 0;
            for (int i = 0; i < stscFirstChunk.length; i++) {
                int firstChunk = stscFirstChunk[i] - 1;
                int nextFirst = i + 1 < stscFirstChunk.length ? stscFirstChunk[i + 1] - 1 : chunkOffsets.length;
                int perChunk = stscSamplesPerChunk[i];
                long segSamples = (long) (nextFirst - firstChunk) * perChunk;
                if (sample + segSamples > sampleIndex) {
                    return firstChunk + (int) ((sampleIndex - sample) / perChunk);
                }
                sample += segSamples;
            }
            return chunkOffsets.length - 1;
        }

        public long chunkStart(int chunkIndex) {
            return chunkOffsets[Math.max(0, Math.min(chunkIndex, chunkOffsets.length - 1))];
        }

        public long chunkEnd(int chunkIndex) {
            int ci = Math.max(0, Math.min(chunkIndex, chunkOffsets.length - 1));
            long size = 0;
            int perChunk = 0;
            for (int i = 0; i < stscFirstChunk.length; i++) {
                int firstChunk = stscFirstChunk[i] - 1;
                int nextFirst = i + 1 < stscFirstChunk.length ? stscFirstChunk[i + 1] - 1 : chunkOffsets.length;
                if (ci >= firstChunk && ci < nextFirst) {
                    perChunk = stscSamplesPerChunk[i];
                    break;
                }
            }
            if (constantSampleSize > 0) {
                size = constantSampleSize * perChunk;
            } else if (sampleSizes != null) {
                long firstSample = 0;
                for (int i = 0; i < stscFirstChunk.length; i++) {
                    int firstChunk = stscFirstChunk[i] - 1;
                    int nextFirst = i + 1 < stscFirstChunk.length ? stscFirstChunk[i + 1] - 1 : chunkOffsets.length;
                    if (ci >= firstChunk && ci < nextFirst) {
                        firstSample += (long) (ci - firstChunk) * stscSamplesPerChunk[i];
                        break;
                    }
                    firstSample += (long) (nextFirst - firstChunk) * stscSamplesPerChunk[i];
                }
                for (int s = 0; s < perChunk && firstSample + s < sampleSizes.length; s++) {
                    size += sampleSizes[(int) firstSample + s];
                }
            }
            return chunkOffsets[ci] + size;
        }
    }

    public final ArrayList<Track> tracks = new ArrayList<>();
    /** Absolute offset of the moov box, -1 when it was not inside the parsed window. */
    public long moovOffset = -1;
    public long moovSize = 0;
    /** True when the head window ended before a moov box header: the moov is behind the mdat. */
    public boolean moovAfterMdat;

    private static class R {
        final byte[] b;
        final long base;
        R(byte[] b, long base) { this.b = b; this.base = base; }
        long u32(long p) {
            int i = (int) (p - base);
            return ((long) (b[i] & 0xff) << 24) | ((b[i + 1] & 0xff) << 16) | ((b[i + 2] & 0xff) << 8) | (b[i + 3] & 0xff);
        }
        long u64(long p) {
            int i = (int) (p - base);
            long v = 0;
            for (int k = 0; k < 8; k++) v = (v << 8) | (b[i + k] & 0xffL);
            return v;
        }
        int u16(long p) {
            int i = (int) (p - base);
            return ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
        }
        String type(long p) {
            int i = (int) (p - base);
            return new String(new byte[]{b[i], b[i + 1], b[i + 2], b[i + 3]}, java.nio.charset.StandardCharsets.ISO_8859_1);
        }
        boolean fits(long p, long need) {
            return p - base + need <= b.length;
        }
    }

    /**
     * Parses a window that starts at file offset 0 (the head). Returns null on a hard parse
     * failure. After this call, either moovOffset >= 0 (moov fully inside the window) or
     * moovAfterMdat is set and the caller must fetch the tail and call parseMoov on it.
     */
    public static Mp4RangeIndex parseHead(byte[] head, long fileSize) {
        Mp4RangeIndex ix = new Mp4RangeIndex();
        R r = new R(head, 0);
        long p = 0;
        try {
            while (r.fits(p, 8)) {
                long size = r.u32(p);
                String type = r.type(p + 4);
                long header = 8;
                if (size == 1) {
                    if (!r.fits(p, 16)) break;
                    size = r.u64(p + 8);
                    header = 16;
                } else if (size == 0) {
                    size = fileSize - p;
                }
                if (size < header) return null;
                if ("moov".equals(type)) {
                    ix.moovOffset = p;
                    ix.moovSize = size;
                    if (!r.fits(p, size)) {
                        // moov starts here but runs past the window: caller refetches a bigger head
                        return ix;
                    }
                    if (!ix.parseMoov(r, p + header, p + size)) return null;
                    return ix;
                }
                if ("mdat".equals(type)) {
                    ix.moovAfterMdat = true;
                    return ix;
                }
                p += size;
            }
        } catch (Throwable t) {
            return null;
        }
        ix.moovAfterMdat = true; // window ended without a moov: assume it is at the end
        return ix;
    }

    /** Parses a moov box located inside an arbitrary window (head or tail). */
    public boolean parseMoovWindow(byte[] window, long windowBase, long moovAbsOffset, long moovSize) {
        R r = new R(window, windowBase);
        long header = r.u32(moovAbsOffset) == 1 ? 16 : 8;
        return parseMoov(r, moovAbsOffset + header, moovAbsOffset + moovSize);
    }

    private boolean parseMoov(R r, long p, long end) {
        try {
            while (p + 8 <= end) {
                long size = r.u32(p);
                String type = r.type(p + 4);
                long header = size == 1 ? 16 : 8;
                if (size == 0) size = end - p;
                if (size < header || p + size > end) return false;
                if ("trak".equals(type)) {
                    Track t = parseTrak(r, p + header, p + size);
                    if (t != null && t.sampleCount > 0 && t.chunkOffsets.length > 0) {
                        tracks.add(t);
                    }
                }
                p += size;
            }
            return !tracks.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    private Track parseTrak(R r, long p, long end) {
        Track t = new Track();
        while (p + 8 <= end) {
            long size = r.u32(p);
            String type = r.type(p + 4);
            long header = size == 1 ? 16 : 8;
            if (size == 0) size = end - p;
            if (size < header || p + size > end) return null;
            if ("mdia".equals(type)) {
                if (!parseMdia(r, t, p + header, p + size)) return null;
            }
            p += size;
        }
        return t.timescale > 0 ? t : null;
    }

    private boolean parseMdia(R r, Track t, long p, long end) {
        while (p + 8 <= end) {
            long size = r.u32(p);
            String type = r.type(p + 4);
            long header = size == 1 ? 16 : 8;
            if (size == 0) size = end - p;
            if (size < header || p + size > end) return false;
            if ("mdhd".equals(type)) {
                long version = r.u32(p + header) >>> 24;
                // after version+flags: v0 = creation(4)+modification(4), v1 = creation(8)+modification(8)
                t.timescale = (int) r.u32(p + header + (version == 1 ? 20 : 12));
            } else if ("hdlr".equals(type)) {
                t.video = "vide".equals(r.type(p + header + 8));
            } else if ("minf".equals(type)) {
                if (!parseMinf(r, t, p + header, p + size)) return false;
            }
            p += size;
        }
        return true;
    }

    private boolean parseMinf(R r, Track t, long p, long end) {
        while (p + 8 <= end) {
            long size = r.u32(p);
            String type = r.type(p + 4);
            long header = size == 1 ? 16 : 8;
            if (size == 0) size = end - p;
            if (size < header || p + size > end) return false;
            if ("stbl".equals(type)) {
                return parseStbl(r, t, p + header, p + size);
            }
            p += size;
        }
        return false;
    }

    private boolean parseStbl(R r, Track t, long p, long end) {
        boolean haveStts = false, haveStsc = false, haveStsz = false, haveStco = false;
        while (p + 8 <= end) {
            long size = r.u32(p);
            String type = r.type(p + 4);
            long header = size == 1 ? 16 : 8;
            if (size == 0) size = end - p;
            if (size < header || p + size > end) return false;
            long body = p + header + 4; // skip version+flags
            if ("stts".equals(type)) {
                long count = r.u32(body);
                t.sttsCount = new long[(int) count];
                t.sttsDelta = new long[(int) count];
                long q = body + 4;
                for (int i = 0; i < count; i++) {
                    t.sttsCount[i] = r.u32(q);
                    t.sttsDelta[i] = r.u32(q + 4);
                    q += 8;
                    t.sampleCount += t.sttsCount[i];
                }
                haveStts = true;
            } else if ("stss".equals(type)) {
                long count = r.u32(body);
                t.stss = new int[(int) count];
                long q = body + 4;
                for (int i = 0; i < count; i++) {
                    t.stss[i] = (int) r.u32(q);
                    q += 4;
                }
            } else if ("stsc".equals(type)) {
                long count = r.u32(body);
                t.stscFirstChunk = new int[(int) count];
                t.stscSamplesPerChunk = new int[(int) count];
                long q = body + 4;
                for (int i = 0; i < count; i++) {
                    t.stscFirstChunk[i] = (int) r.u32(q);
                    t.stscSamplesPerChunk[i] = (int) r.u32(q + 4);
                    q += 12;
                }
                haveStsc = true;
            } else if ("stsz".equals(type)) {
                long constant = r.u32(body);
                long count = r.u32(body + 4);
                t.sampleCount = count;
                if (constant > 0) {
                    t.constantSampleSize = constant;
                } else {
                    t.sampleSizes = new long[(int) count];
                    long q = body + 8;
                    for (int i = 0; i < count; i++) {
                        t.sampleSizes[i] = r.u32(q);
                        q += 4;
                    }
                }
                haveStsz = true;
            } else if ("stco".equals(type) || "co64".equals(type)) {
                long count = r.u32(body);
                t.chunkOffsets = new long[(int) count];
                long q = body + 4;
                boolean wide = "co64".equals(type);
                for (int i = 0; i < count; i++) {
                    t.chunkOffsets[i] = wide ? r.u64(q) : r.u32(q);
                    q += wide ? 8 : 4;
                }
                haveStco = true;
            } else if ("stz2".equals(type)) {
                return false; // compact sizes: not worth the code, caller falls back
            }
            p += size;
        }
        if (!haveStts && t.sampleCount <= 0) return false;
        if (!haveStts) {
            // no time map: treat every sample as one timescale tick (only sane for still images; fail video)
            return false;
        }
        return haveStsc && haveStsz && haveStco;
    }

    /**
     * Byte range covering every track's samples for [startUs, endUs] of the VIDEO track's
     * timeline (endUs <= 0 means to the end of the file). The video start snaps to the
     * previous sync sample; other tracks start at the sample at or before that keyframe's
     * time, matching what MediaExtractor does with SEEK_TO_PREVIOUS_SYNC.
     */
    public long[] rangeFor(long startUs, long endUs, long fileSize) {
        Track video = null;
        for (Track t : tracks) {
            if (t.video) { video = t; break; }
        }
        if (video == null && !tracks.isEmpty()) video = tracks.get(0);
        if (video == null) return null;
        long keyStartUs = startUs;
        int vs = video.sampleAtOrBefore(startUs * video.timescale / 1000000L);
        int vStart = video.prevSyncSample(vs);
        keyStartUs = video.timeOfSampleUs(vStart);
        long startByte = Long.MAX_VALUE;
        long endByte = 0;
        for (Track t : tracks) {
            int start;
            if (t == video) {
                start = vStart;
            } else {
                start = t.sampleAtOrBefore(keyStartUs * t.timescale / 1000000L);
            }
            int end;
            if (endUs <= 0) {
                end = (int) t.sampleCount - 1;
            } else {
                end = t.sampleAtOrBefore(endUs * t.timescale / 1000000L);
            }
            if (end < start) end = start;
            long s = t.chunkStart(t.chunkOfSample(start));
            long e = t.chunkEnd(t.chunkOfSample(end));
            if (s < startByte) startByte = s;
            if (e > endByte) endByte = e;
        }
        if (endUs <= 0 || endByte > fileSize) endByte = fileSize;
        if (startByte == Long.MAX_VALUE || startByte >= endByte) return null;
        return new long[]{startByte, endByte};
    }
}
