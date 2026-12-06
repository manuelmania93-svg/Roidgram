package com.radolyn.ayugram.transfer;

import org.telegram.messenger.FileLog;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Downloads only the bytes a custom cut needs instead of the whole video:
 * the MP4 moov (head and/or tail) plus the mdat span from the keyframe before
 * the cut start to the sample covering the cut end. The pieces are written at
 * their true offsets into a sparse file whose logical size equals the original,
 * so the existing cut code (MediaExtractor based Fast cut and the Exact
 * re-encode) consumes it unchanged. Any failure makes the caller fall back to
 * the normal full download; nothing here is the default path.
 *
 * Transport: upload.getFile with precise offsets, 512 KB chunks, direct DC
 * (no CDN), sequential. Runs on whatever background thread calls fetch().
 */
public class RangeCutDownloader {

    private static final int CHUNK = 512 * 1024;
    private static final long HEAD_SIZE = 1024 * 1024;
    private static final long TAIL_SIZE = 2 * 1024 * 1024;
    private static final long MAX_MOOV = 32 * 1024 * 1024;

    public static class Result {
        public boolean ok;
        public File file;
        public String reason;
        public long fetchedBytes;
    }

    public interface Progress {
        void onProgress(long fetched, long totalNeeded);
    }

    public static Result fetch(int account, org.telegram.messenger.MessageObject messageObject, long cutStartUs, long cutEndUs, File outFile) {
        return fetch(account, messageObject, cutStartUs, cutEndUs, outFile, null);
    }

    public static Result fetch(int account, org.telegram.messenger.MessageObject messageObject, long cutStartUs, long cutEndUs, File outFile, Progress progress) {
        Result res = new Result();
        TLRPC.Document doc = messageObject != null ? messageObject.getDocument() : null;
        if (doc == null || doc.size <= 0) {
            res.reason = "no document or unknown size";
            return res;
        }
        if (doc.dc_id <= 0 || doc.access_hash == 0) {
            res.reason = "document has no dc/access hash";
            return res;
        }
        TLRPC.TL_inputDocumentFileLocation location = new TLRPC.TL_inputDocumentFileLocation();
        location.id = doc.id;
        location.access_hash = doc.access_hash;
        location.file_reference = doc.file_reference != null ? doc.file_reference : new byte[0];
        location.thumb_size = "";

        long size = doc.size;
        byte[] head;
        try {
            head = fetchBytes(account, location, 0, (int) Math.min(HEAD_SIZE, size));
        } catch (Throwable t) {
            res.reason = "head fetch failed: " + t.getMessage();
            return res;
        }
        if (head == null) {
            res.reason = "head fetch failed";
            return res;
        }
        res.fetchedBytes += head.length;
        Mp4RangeIndex ix = Mp4RangeIndex.parseHead(head, size);
        if (ix == null) {
            res.reason = "mp4 box parse failed (not a plain MP4?)";
            return res;
        }

        byte[] tail = null;
        long tailStart = -1;
        if (ix.moovOffset < 0 || ix.tracks.isEmpty()) {
            if (ix.moovOffset >= 0 && ix.tracks.isEmpty() && !ix.moovAfterMdat) {
                // moov starts in the head but overruns the window: refetch a head that covers it
                if (ix.moovOffset + ix.moovSize > MAX_MOOV) {
                    res.reason = "moov too large";
                    return res;
                }
                int need = (int) (ix.moovOffset + ix.moovSize + 8);
                try {
                    head = fetchBytes(account, location, 0, need);
                } catch (Throwable t) {
                    head = null;
                }
                if (head == null) {
                    res.reason = "extended head fetch failed";
                    return res;
                }
                res.fetchedBytes += head.length;
                ix = Mp4RangeIndex.parseHead(head, size);
                if (ix == null || ix.tracks.isEmpty()) {
                    res.reason = "moov parse failed after extended head";
                    return res;
                }
            } else {
                // moov behind the mdat: fetch the tail
                long tailSize = Math.min(TAIL_SIZE, size);
                if (ix.moovSize > 0 && ix.moovSize + 65536 > tailSize) {
                    tailSize = Math.min(ix.moovSize + 65536, MAX_MOOV);
                }
                tailStart = size - tailSize;
                try {
                    tail = fetchBytes(account, location, tailStart, (int) tailSize);
                } catch (Throwable t) {
                    tail = null;
                }
                if (tail == null) {
                    res.reason = "tail fetch failed";
                    return res;
                }
                res.fetchedBytes += tail.length;
                boolean parsed = false;
                // The tail window starts mid-mdat, so a top-level box walk is impossible:
                // scan for the moov signature and validate each candidate by its size field.
                long moovAt = findMoovSignature(tail, tailStart, size, -1);
                while (moovAt >= 0 && !parsed) {
                    long moovSize = boxSize(tail, tailStart, moovAt);
                    if (moovSize > 0 && moovSize <= MAX_MOOV && moovAt + moovSize <= size) {
                        if (moovAt + moovSize > tailStart + tail.length) {
                            // moov starts in the window but runs past it: refetch the exact span
                            tailStart = moovAt;
                            try {
                                tail = fetchBytes(account, location, tailStart, (int) moovSize);
                            } catch (Throwable t) {
                                tail = null;
                            }
                            if (tail == null) {
                                res.reason = "moov span fetch failed";
                                return res;
                            }
                            res.fetchedBytes += tail.length;
                        }
                        ix = new Mp4RangeIndex();
                        ix.moovOffset = moovAt;
                        ix.moovSize = moovSize;
                        parsed = ix.parseMoovWindow(tail, tailStart, moovAt, moovSize);
                    }
                    if (!parsed) {
                        moovAt = findMoovSignature(tail, tailStart, size, moovAt);
                    }
                }
                if (!parsed) {
                    res.reason = "no parseable moov in tail";
                    return res;
                }
            }
        }

        long[] range = ix.rangeFor(cutStartUs, cutEndUs, size);
        if (range == null) {
            res.reason = "could not map the cut range to bytes";
            return res;
        }
        long rangeLen = range[1] - range[0];
        if (rangeLen >= size) {
            res.reason = "cut range covers nearly the whole file - full download is cheaper";
            return res;
        }

        byte[] body;
        try {
            body = fetchBytes(account, location, range[0], rangeLen, progress, res.fetchedBytes, head.length + (tail != null ? tail.length : 0) + rangeLen);
        } catch (Throwable t) {
            body = null;
        }
        if (body == null) {
            res.reason = "range fetch failed";
            return res;
        }
        res.fetchedBytes += body.length;

        try {
            RandomAccessFile out = new RandomAccessFile(outFile, "rw");
            out.write(head);
            if (tail != null) {
                out.seek(tailStart);
                out.write(tail);
            }
            out.seek(range[0]);
            out.write(body);
            out.setLength(size);
            out.close();
        } catch (Throwable t) {
            res.reason = "assemble failed: " + t.getMessage();
            return res;
        }
        res.ok = true;
        res.file = outFile;
        return res;
    }

    /**
     * Scans a tail window for a plausible moov box: the four ASCII bytes "moov" whose
     * preceding 4-byte size keeps the box inside the file. afterOffset skips candidates
     * already tried (-1 to start). Returns the absolute file offset, -1 when none is left.
     */
    private static long findMoovSignature(byte[] window, long windowBase, long fileSize, long afterOffset) {
        for (int i = 4; i + 4 <= window.length; i++) {
            if (window[i] == 'm' && window[i + 1] == 'o' && window[i + 2] == 'o' && window[i + 3] == 'v') {
                long at = windowBase + i - 4;
                if (afterOffset >= 0 && at <= afterOffset) continue;
                long size = boxSize(window, windowBase, at);
                if (size >= 8 && at + size <= fileSize) {
                    return at;
                }
            }
        }
        return -1;
    }

    private static long boxSize(byte[] window, long windowBase, long boxOffset) {
        int i = (int) (boxOffset - windowBase);
        if (i + 8 > window.length) return -1;
        long size = ((long) (window[i] & 0xff) << 24) | ((window[i + 1] & 0xff) << 16) | ((window[i + 2] & 0xff) << 8) | (window[i + 3] & 0xff);
        if (size == 1) {
            if (i + 16 > window.length) return -1;
            size = 0;
            for (int k = 0; k < 8; k++) size = (size << 8) | (window[i + 8 + k] & 0xffL);
        }
        return size;
    }

    private static byte[] fetchBytes(int account, TLRPC.InputFileLocation location, long offset, long length) throws Exception {
        return fetchBytes(account, location, offset, length, null, 0, 0);
    }

    /** Blocking sequential range fetch; offsets aligned down to 4 KB, limits multiples of 4 KB. */
    private static byte[] fetchBytes(int account, TLRPC.InputFileLocation location, long offset, long length, Progress progress, long alreadyFetched, long totalPlanned) throws Exception {
        if (length <= 0) return new byte[0];
        if (length > Integer.MAX_VALUE - 8192) throw new Exception("range too large");
        long alignedStart = (offset / 4096) * 4096;
        long skip = offset - alignedStart;
        long total = skip + length;
        byte[] out = new byte[(int) (total + 4096)];
        int written = 0;
        long pos = alignedStart;
        while (pos < alignedStart + total) {
            int want = (int) Math.min(CHUNK, alignedStart + total - pos);
            want = (want + 4095) / 4096 * 4096;
            byte[] part = fetchChunk(account, location, pos, want);
            if (part == null || part.length == 0) {
                throw new Exception("empty chunk at " + pos);
            }
            int copy = (int) Math.min(part.length, out.length - written);
            System.arraycopy(part, 0, out, written, copy);
            written += copy;
            pos += part.length;
            if (progress != null) {
                progress.onProgress(alreadyFetched + written, totalPlanned);
            }
        }
        byte[] exact = new byte[(int) length];
        System.arraycopy(out, (int) skip, exact, 0, (int) length);
        return exact;
    }

    private static byte[] fetchChunk(int account, TLRPC.InputFileLocation location, long offset, int limit) {
        for (int attempt = 0; attempt < 2; attempt++) {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<byte[]> data = new AtomicReference<>();
            AtomicReference<String> err = new AtomicReference<>();
            TLRPC.TL_upload_getFile req = new TLRPC.TL_upload_getFile();
            req.location = location;
            req.offset = offset;
            req.limit = limit;
            req.precise = true;
            req.cdn_supported = false;
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                if (error == null && response instanceof TLRPC.TL_upload_file) {
                    NativeByteBuffer nbb = ((TLRPC.TL_upload_file) response).bytes;
                    if (nbb != null) {
                        nbb.rewind();
                        int n = nbb.limit();
                        byte[] b = new byte[n];
                        nbb.buffer.get(b);
                        data.set(b);
                        nbb.reuse();
                    }
                } else if (error != null) {
                    err.set(error.code + " " + error.text);
                }
                latch.countDown();
            });
            try {
                if (!latch.await(45, TimeUnit.SECONDS)) {
                    err.set("timeout");
                }
            } catch (InterruptedException ie) {
                return null;
            }
            if (data.get() != null) {
                return data.get();
            }
            FileLog.d("range cut: chunk at " + offset + " failed (" + err.get() + ")" + (attempt == 0 ? ", retrying" : ""));
        }
        return null;
    }
}
