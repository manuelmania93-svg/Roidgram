package com.radolyn.ayugram.transfer;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.StatFs;

import com.radolyn.ayugram.AyuForward;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/**
 * Runs one locked-content job at a time in small batches (one message or one album).
 * Every state change is persisted before and after the upload. A foreground service keeps
 * the process alive while a job runs.
 *
 * Staging: the only files this runner deletes are the ones its own batch downloaded
 * (the file did not exist before the batch) and only after that item was sent.
 * Files that already existed are never touched. At most one batch is staged at a time.
 */
public class LockedTransferRunner {
    public interface Listener {
        void onChanged();
    }

    private static final long LOW_SPACE_MARGIN = 256L * 1024 * 1024;
    private static final int MAX_FAIL_STREAK = 5;
    private static final int MAX_AUTO_RESUME = 8;

    private static volatile LockedTransferJob current;
    // Process-local only; never loaded from disk or used by Resume.
    private static LockedTransferJob cleanIdleNativePredecessor;
    private static LockedTransferJob guardedNativeTail;
    private static final java.util.Map<LockedTransferJob, ArrayList<MessageObject>> guardedSuccessors = new java.util.LinkedHashMap<>();
    private static LockedTransferJob seedOwner;
    private static final HashMap<Integer, MessageObject> seedCache = new HashMap<>();
    private static AyuForward forward;
    private static volatile boolean stopRequested;
    private static volatile boolean cancelRequested;
    private static String status = "";
    private static int failStreak;
    private static int autoResumeRetries;
    // v4.53: after a multi-id forward batch fails on one bad id, the next batch carries a
    // single id so the bad one is isolated and marked failed instead of blocking the rest.
    private static boolean forwardIsolate;
    /** v4.65: strict order - an uncertain item BLOCKS the queue instead of being skipped. */
    private static volatile boolean stoppedOnUncertain;
    private static final HashMap<Integer, MessageObject> cache = new HashMap<>();
    private static MessageObject threadTop;
    private static Listener listener;

    public static void setListener(Listener l) {
        listener = l;
    }

    private static volatile boolean compressing;

    public static void setVideoCompressionActive(boolean v) {
        compressing = v;
        if (v) {
            status = "Compressing video to fit the upload limit (this can take a while)...";
            progressPhase = "Compressing";
            progressPct = 0;
            progressFraction = 0f;
            compStart = System.currentTimeMillis();
            lastProgAt = compStart;
            lastDecAt = lastEncAt = compStart;
            startTicker();
        } else {
            progressPhase = "";
            progressPct = -1;
            progressFraction = -1f;
            watchFile = null;
            status = "Compression finished. Preparing the upload...";
            detail = "";
            waitingUpload = true;
            compStart = System.currentTimeMillis();
            startTicker();
        }
        ensureUploadObserver();
        changed();
    }

    // v4.10 diagnostics: what the compression is doing right now
    private static volatile String detail = "";
    private static volatile java.io.File watchFile;
    private static volatile long compStart;
    private static volatile long lastProgAt;
    private static volatile String stage = "";
    private static volatile boolean tickerOn;
    private static volatile boolean waitingUpload;

    private static volatile long totalUs, decPts, encPts, decFrames, encFrames, encBytes, lastDecAt, lastEncAt;
    private static volatile long statsStartedAt;

    public static long getDecodedFrames() { return decFrames; }
    public static long getStatsStartedAt() { return statsStartedAt; }
    private static volatile String lastEvent = "";
    private static volatile boolean splitMode;
    private static volatile long splitWritten;
    private static volatile String uploadLabel = "";
    /** Item the running forward is working on; used to persist per-part send states. */
    private static volatile int activeItemId;
    /** v4.65: "Album item 3/10" while the active item belongs to a media group, else "". */
    private static volatile String activeItemGroupInfo = "";
    public static String getActiveItemGroupInfo() { return activeItemGroupInfo; }
    // v4.55: what the job card shows for the item in flight right now
    private static volatile String activeItemLabel = "";
    private static volatile int activeItemPct = -1;
    private static volatile boolean activeItemDownloading;

    public static String getActiveItemLabel() {
        return activeItemLabel;
    }

    public static int getActiveItemPct() {
        return activeItemPct;
    }

    public static boolean isActiveItemDownloading() {
        return activeItemDownloading;
    }

    /** Short human label for a queued item: real file name when there is one, else a media description. */
    static String labelFor(MessageObject m) {
        try {
            String name = m.getFileName();
            if (name != null && !name.isEmpty() && !"file".equals(name)) {
                return trimLabel(name);
            }
            if (m.isVideo() || m.isRoundVideo()) {
                int d = (int) Math.round(m.getDuration());
                return "Video " + (d / 60) + ":" + String.format("%02d", d % 60);
            }
            if (m.isPhoto()) {
                return "Photo";
            }
            if (m.isGif()) {
                return "GIF";
            }
            if (m.isVoice()) {
                return "Voice message";
            }
            if (m.isMusic()) {
                return "Audio";
            }
            if (m.isSticker()) {
                return "Sticker";
            }
            if (m.isDocument()) {
                return "Document";
            }
            CharSequence t = m.messageText;
            String s = t != null ? t.toString().replace('\n', ' ').trim() : "";
            return s.isEmpty() ? "Message #" + m.getId() : trimLabel(s);
        } catch (Throwable e) {
            return "Message #" + m.getId();
        }
    }

    private static String trimLabel(String s) {
        return s.length() > 60 ? s.substring(0, 57) + "..." : s;
    }

    // v4.55: while a run is active, polls the current item's source-download progress
    // (ImageLoader's live download progress) so the card can show "Downloading from source".
    private static String lastShownAlbumDiagnostic;
    private static final Runnable itemTicker = new Runnable() {
        @Override
        public void run() {
            if (current == null) {
                return;
            }
            updateActiveItemProgress();
            String diagnostic = albumDiagnostic(current);
            if (!java.util.Objects.equals(lastShownAlbumDiagnostic, diagnostic)) {
                lastShownAlbumDiagnostic = diagnostic;
                changed();
            }
            AndroidUtilities.runOnUIThread(this, 800);
        }
    };

    private static void updateActiveItemProgress() {
        if (current == null || compressing) {
            return;
        }
        int id = activeItemId;
        if (id == 0) {
            // v4.56: batch download phase. The engine downloads the batch's source files
            // BEFORE the per-item loop starts, so no onItemStart has fired and without
            // this branch the card shows nothing for most of the wall time. Show the
            // first pending item's live download instead.
            if (!current.reupload) {
                return;
            }
            int firstPending = current.nextPendingIndex(0);
            if (firstPending < 0) {
                return;
            }
            MessageObject pm = cache.get(current.ids.get(firstPending));
            if (pm == null || pm.getDocument() == null) {
                return;
            }
            String dlKey = FileLoader.getAttachFileName(pm.getDocument());
            Float dlProg = ImageLoader.getInstance().getFileProgress(dlKey);
            boolean dlLoading = FileLoader.getInstance(current.account).isLoadingFile(dlKey);
            if ((dlProg == null || dlProg >= 1f) && !dlLoading) {
                return;
            }
            String wasLabel2 = activeItemLabel;
            boolean wasDl2 = activeItemDownloading;
            int wasPct2 = activeItemPct;
            String wasPhase2 = progressPhase;
            String lbl = current.labels.get(pm.getId());
            activeItemLabel = lbl != null ? lbl : labelFor(pm);
            activeItemDownloading = true;
            activeItemPct = (dlProg != null && dlProg < 1f) ? Math.min(99, (int) (dlProg * 100)) : -1;
            progressPct = activeItemPct;
            progressFraction = (dlProg != null && dlProg < 1f) ? dlProg : -1f;
            progressPhase = "Downloading from source";
            if (!java.util.Objects.equals(wasLabel2, activeItemLabel) || wasDl2 != activeItemDownloading
                    || wasPct2 != activeItemPct || !java.util.Objects.equals(wasPhase2, progressPhase)) {
                changed();
            }
            return;
        }
        MessageObject m = cache.get(id);
        if (m == null || m.getDocument() == null) {
            return;
        }
        boolean wasDl = activeItemDownloading;
        int wasPct = activeItemPct;
        String wasPhase = progressPhase;
        if (progressPhase != null && progressPhase.startsWith("Uploading")) {
            activeItemDownloading = false;
            activeItemPct = progressPct;
        } else {
            String key = FileLoader.getAttachFileName(m.getDocument());
            Float p = ImageLoader.getInstance().getFileProgress(key);
            if (p != null && p < 1f) {
                activeItemDownloading = true;
                activeItemPct = Math.min(99, (int) (p * 100));
                progressPhase = "Downloading from source";
                progressPct = activeItemPct;
                progressFraction = p;
            } else if (FileLoader.getInstance(current.account).isLoadingFile(key)) {
                activeItemDownloading = true;
                activeItemPct = -1;
                progressPhase = "Downloading from source";
                progressPct = -1;
                progressFraction = -1f;
            } else if (activeItemDownloading) {
                activeItemDownloading = false;
                activeItemPct = -1;
                progressPhase = "Preparing upload";
                progressPct = -1;
                progressFraction = -1f;
            }
        }
        if (wasDl != activeItemDownloading || wasPct != activeItemPct || !java.util.Objects.equals(wasPhase, progressPhase)) {
            changed();
        }
    }

    /** Which part is uploading right now, e.g. "part 3/49" - shown in the Uploading line. */
    public static void setUploadLabel(String s) {
        uploadLabel = s == null ? "" : s;
    }

    // Big detail list: chosen path, source info, stage timings, upload speed.
    private static volatile String chosenPath = "";
    private static volatile String sourceInfo = "";
    private static volatile String stageHistory = "";
    private static volatile long stageStartedAt;
    private static volatile long upSpeedBps;
    private static volatile long lastUpBytes = -1, lastUpAt, lastUpTotal;

    public static void setChosenPath(String p) {
        chosenPath = p == null ? "" : p;
        changed();
    }

    public static void setSourceInfo(String s) {
        sourceInfo = s == null ? "" : s;
        changed();
    }

    // Per-part status list for the Locked transfers screen ("bigger list"):
    // state per index: 0 waiting, 1 uploading, 2 sent, 3 failed.
    private static volatile int[] partStates;
    private static volatile int partUploadPct;
    private static volatile long partsTotalBytes, partsSentBytes;

    public static void setPartsTotal(int n, long totalBytes) {
        partStates = n > 0 ? new int[n] : null;
        partsTotalBytes = totalBytes;
        partsSentBytes = 0;
        partUploadPct = 0;
        changed();
    }

    public static void notePartUploading(int i, int pct) {
        int[] ps = partStates;
        if (ps == null || i < 0 || i >= ps.length) return;
        ps[i] = 1;
        partUploadPct = Math.max(0, Math.min(100, pct));
    }

    public static void notePartDone(int i, boolean sent, long partBytes) {
        int[] ps = partStates;
        if (ps == null || i < 0 || i >= ps.length) return;
        ps[i] = sent ? 2 : 3;
        if (sent) partsSentBytes += partBytes;
        partUploadPct = 0;
        LockedTransferJob j = current;
        if (j != null && activeItemId != 0) {
            j.notePartState(activeItemId, i, sent);
            LockedTransferStore.changed();
        }
        changed();
    }

    /** Split finished and the upload starts: persist the session so a restart can reuse the parts. */
    public static void noteSplitReady(int messageId, int parts) {
        LockedTransferJob j = current;
        if (j != null) {
            j.noteSplitReady(messageId, parts);
            LockedTransferStore.changed();
        }
    }

    /** Marks an already-sent part on a resumed split upload (display totals only, nothing re-sends). */
    public static void notePartPreSent(int i, long partBytes) {
        int[] ps = partStates;
        if (ps == null || i < 0 || i >= ps.length) return;
        ps[i] = 2;
        partsSentBytes += partBytes;
    }

    /** Compact ranges: "1-3 sent | 4 uploading 82% | 5-49 waiting", plus sent count. */
    private static String partsSummary() {
        int[] ps = partStates;
        if (ps == null) return "";
        String[] names = {"waiting", "uploading", "sent", "failed"};
        int sent = 0;
        for (int st : ps) if (st == 2) sent++;
        StringBuilder b = new StringBuilder("Parts: ").append(sent).append('/').append(ps.length)
                .append(" sent · ").append(ps.length - sent).append(" left · ")
                .append(partsSentBytes >> 20).append('/').append(partsTotalBytes >> 20).append(" MB sent");
        int i = 0;
        while (i < ps.length) {
            int st = ps[i], j = i;
            while (j + 1 < ps.length && ps[j + 1] == st) j++;
            b.append("\n").append(i + 1);
            if (j > i) b.append('-').append(j + 1);
            b.append(' ').append(names[st]);
            if (st == 1) b.append(' ').append(partUploadPct).append('%');
            i = j + 1;
        }
        return b.toString();
    }

    /** Split mode: the ticker shows split progress instead of the decoder/encoder lines. */
    public static void setSplitMode(boolean on) {
        splitMode = on;
        if (on) {
            splitWritten = 0;
            lastEvent = "";
            status = "Splitting the video losslessly into parts (this can take a while)...";
            progressPhase = "Splitting losslessly";
            progressPct = 0;
            progressFraction = 0f;
            lastDecAt = lastEncAt = System.currentTimeMillis();
        } else {
            lastEvent = "";
            status = "";
        }
        changed();
    }

    private static String fmtEta(long sec) {
        if (sec < 0) return "";
        if (sec < 60) return "~" + sec + " s";
        if (sec < 3600) return "~" + (sec / 60) + ":" + String.format("%02d", sec % 60) + " min";
        return "~" + (sec / 3600) + " h " + ((sec % 3600) / 60) + " min";
    }

    /** Keyframe-index phase of the lossless split: pct of the duration indexed, measured ETA. */
    public static void noteSplitIndex(int pct, long etaSec) {
        progressPct = Math.max(0, Math.min(100, pct));
        progressFraction = progressPct / 100f;
        lastEvent = "Indexing keyframes: " + progressPct + "%"
                + (etaSec >= 0 ? " · ETA " + fmtEta(etaSec) : "");
        changed();
    }

    /** Split-write phase: continuous overall pct (position in the source), measured ETA. */
    public static void noteSplitWrite(int pct, long etaSec) {
        progressPct = Math.max(0, Math.min(100, pct));
        progressFraction = progressPct / 100f;
        lastEvent = "Writing parts: " + progressPct + "%"
                + (etaSec >= 0 ? " · ETA " + fmtEta(etaSec) : "");
        changed();
    }

    public static void noteSplitPart(int i, int n, long bytes) {
        splitWritten += bytes;
        lastEvent = "Part " + i + "/" + n + ": " + (bytes >> 20) + " MB";
        progressPct = Math.max(0, Math.min(100, Math.round(i * 100f / n)));
        progressFraction = progressPct / 100f;
        lastProgAt = System.currentTimeMillis();
        changed();
    }

    public static void noteDecoded(long ptsUs, boolean rendered) {
        decPts = Math.max(decPts, ptsUs);
        decFrames++;
        lastDecAt = System.currentTimeMillis();
    }

    public static void noteEncoded(long ptsUs, long bytes) {
        encPts = Math.max(encPts, ptsUs);
        encFrames++;
        encBytes += bytes;
        lastEncAt = System.currentTimeMillis();
        if (totalUs > 0) {
            int pct = (int) Math.max(0, Math.min(100, encPts * 100 / totalUs));
            if (pct != progressPct) {
                progressPct = pct;
                progressFraction = pct / 100f;
                progressPhase = "Compressing";
                lastProgAt = lastEncAt;
            }
        }
    }

    public static void noteEvent(String e) {
        lastEvent = e;
    }

    private static String lastAgo(long frames, long at, long now) {
        if (frames == 0 || at <= 0) {
            return "none yet";
        }
        return "last " + (Math.max(0, now - at) / 1000) + " s ago";
    }

    private static String mmss(long us) {
        long s = us / 1000000L;
        return (s / 60) + ":" + String.format("%02d", s % 60);
    }

    public static void resetFrameStats(long durationMs) {
        statsStartedAt = System.currentTimeMillis();
        totalUs = durationMs * 1000L;
        decPts = encPts = decFrames = encFrames = encBytes = 0;
        lastDecAt = lastEncAt = System.currentTimeMillis();
        lastEvent = "";
    }

    public static String getDetail() {
        return detail;
    }

    public static void setStage(String s) {
        long now = System.currentTimeMillis();
        if (!stage.isEmpty() && stageStartedAt > 0) {
            long secs = Math.max(0, (now - stageStartedAt) / 1000);
            String done = stage + " (" + (secs / 60) + ":" + String.format("%02d", secs % 60) + ")";
            stageHistory = stageHistory.isEmpty() ? done : (stageHistory + " | " + done);
            if (stageHistory.length() > 400) stageHistory = stageHistory.substring(stageHistory.length() - 400);
        }
        stage = s == null ? "" : s;
        stageStartedAt = now;
        changed();
    }

    public static void setStageStatus(String s) {
        status = s;
        changed();
    }

    /** Fresh display state for a new oversize item: drops leftover lines from the previous file. */
    public static void resetDisplay() {
        chosenPath = "";
        sourceInfo = "";
        stageHistory = "";
        stage = "";
        stageStartedAt = 0;
        lastEvent = "";
        partStates = null;
        partUploadPct = 0;
        uploadLabel = "";
        upSpeedBps = 0;
        lastUpBytes = -1;
        changed();
    }

    public static void setCompressionWatch(java.io.File f, int attempt, long bitrate) {
        watchFile = f;
        progressPct = 0;
        progressFraction = 0f;
        uploadLabel = "";
        partStates = null;
        partUploadPct = 0;
        stageStartedAt = 0;
        upSpeedBps = 0;
        lastUpBytes = -1;
        compStart = System.currentTimeMillis();
        lastProgAt = compStart;
        lastDecAt = lastEncAt = compStart;
        stage = "Encode attempt " + attempt + " at " + (bitrate / 1000) + " kbit/s video";
        changed();
    }

    private static void startTicker() {
        AndroidUtilities.runOnUIThread(() -> {
            if (tickerOn) {
                return;
            }
            tickerOn = true;
            final Runnable[] r = new Runnable[1];
            r[0] = () -> {
                if (!compressing && !waitingUpload) {
                    tickerOn = false;
                    return;
                }
                long now = System.currentTimeMillis();
                if (!compressing) {
                    long w = (now - compStart) / 1000;
                    detail = "Waiting for the upload to start: " + w + " s" + (w > 30 ? " (nothing sent yet, still in the app's send queue)" : "");
                    changed();
                    AndroidUtilities.runOnUIThread(r[0], 1500);
                    return;
                }
                java.io.File f = watchFile;
                long size = f != null ? f.length() : 0;
                long el = (now - compStart) / 1000;
                long idle = (now - lastProgAt) / 1000;
                if (splitMode) {
                    detail = (sourceInfo.isEmpty() ? "" : sourceInfo + "\n")
                            + (chosenPath.isEmpty() ? "" : "Path: " + chosenPath + "\n")
                            + stage + "\nRunning " + (el / 60) + ":" + String.format("%02d", el % 60)
                            + " | split so far " + (splitWritten >> 20) + " MB"
                            + (lastEvent.isEmpty() ? "" : "\nSplitting: " + lastEvent);
                    changed();
                    AndroidUtilities.runOnUIThread(r[0], 1500);
                    return;
                }
                String header = (sourceInfo.isEmpty() ? "" : sourceInfo + "\n")
                        + (chosenPath.isEmpty() ? "" : "Path: " + chosenPath + "\n")
                        + (stageHistory.isEmpty() ? "" : stageHistory + "\n");
                String partsLine = partsSummary();
                if (!partsLine.isEmpty()) {
                    detail = header + (detail.isEmpty() ? stage : detail) + "\n" + partsLine;
                    changed();
                    AndroidUtilities.runOnUIThread(r[0], 1500);
                    return;
                }
                detail = header + stage + "\nRunning " + (el / 60) + ":" + String.format("%02d", el % 60)
                        + " | output file " + (size >> 20) + " MB (" + (encBytes >> 20) + " MB encoded)"
                        + "\nDecoded " + mmss(decPts) + " of " + mmss(totalUs) + " (" + decFrames + " frames, " + lastAgo(decFrames, lastDecAt, now) + ")"
                        + "\nEncoded " + mmss(encPts) + " (" + encFrames + " frames, " + lastAgo(encFrames, lastEncAt, now) + ")"
                        + (lastEvent.isEmpty() ? "" : "\n" + lastEvent);
                changed();
                AndroidUtilities.runOnUIThread(r[0], 1500);
            };
            AndroidUtilities.runOnUIThread(r[0], 1500);
        });
    }

    // v4.9 live progress: phase text and 0..100 (or -1 when unknown)
    private static volatile String progressPhase = "";
    private static volatile int progressPct = -1;
    /** v4.76: real 0..1 progress for ETA/stall sampling and one-decimal display; -1 when unknown. */
    private static volatile float progressFraction = -1f;
    private static volatile long lastProgressPush;
    private static boolean observerAdded;

    public static String getProgressPhase() {
        return progressPhase;
    }

    public static int getProgressPct() {
        return progressPct;
    }

    public static float getProgressFraction() {
        return progressFraction;
    }

    /** Called from the compressor with 0..1. Throttled to about 2 updates per second. */
    public static void setCompressionProgress(float fraction) {
        int pct = Math.max(0, Math.min(100, Math.round(fraction * 100f)));
        progressPhase = "Compressing";
        if (pct == progressPct) {
            return;
        }
        progressPct = pct;
        lastProgAt = System.currentTimeMillis();
        long now = System.currentTimeMillis();
        if (now - lastProgressPush >= 500 || pct >= 100) {
            lastProgressPush = now;
            changed();
        }
    }

    private static void ensureUploadObserver() {
        AndroidUtilities.runOnUIThread(() -> {
            if (observerAdded) {
                return;
            }
            observerAdded = true;
            final org.telegram.messenger.NotificationCenter.NotificationCenterDelegate d = (id, account, args) -> {
                if (id != org.telegram.messenger.NotificationCenter.fileUploadProgressChanged || current == null || compressing) {
                    return;
                }
                try {
                    long up = (Long) args[1];
                    long total = (Long) args[2];
                    if (total < 5L * 1024 * 1024) {
                        return;
                    }
                    int pct = (int) Math.max(0, Math.min(100, up * 100 / total));
                    long nowUp = System.currentTimeMillis();
                    if (total == lastUpTotal && lastUpBytes >= 0 && up > lastUpBytes && nowUp > lastUpAt) {
                        long inst = (up - lastUpBytes) * 1000 / (nowUp - lastUpAt);
                        upSpeedBps = upSpeedBps == 0 ? inst : (upSpeedBps * 3 + inst) / 4;
                    } else if (total != lastUpTotal) {
                        upSpeedBps = 0;
                    }
                    lastUpBytes = up; lastUpAt = nowUp; lastUpTotal = total;
                    int[] psNow = partStates;
                    if (psNow != null) {
                        for (int k = 0; k < psNow.length; k++) if (psNow[k] == 1) { partUploadPct = pct; break; }
                    }
                    waitingUpload = false;
                    detail = "";
                    // Generic on purpose: this observer fires for ANY upload, compressed or not.
                    status = "Uploading video...";
                    progressPhase = "Uploading " + (uploadLabel.isEmpty() ? "" : uploadLabel + " ") + (up >> 20) + " / " + (total >> 20) + " MB"
                            + (upSpeedBps > 0 ? " · " + (upSpeedBps >= 1048576 ? (upSpeedBps >> 20) + " MB/s" : (upSpeedBps >> 10) + " KB/s") : "");
                    if (pct != progressPct) {
                        progressPct = pct;
                        progressFraction = pct / 100f;
                        long now = System.currentTimeMillis();
                        if (now - lastProgressPush >= 700 || pct >= 100) {
                            lastProgressPush = now;
                            changed();
                        }
                    }
                } catch (Throwable ignore) {
                }
            };
            uploadDelegate = d;
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                org.telegram.messenger.NotificationCenter.getInstance(a).addObserver(d, org.telegram.messenger.NotificationCenter.fileUploadProgressChanged);
            }
        });
    }

    private static org.telegram.messenger.NotificationCenter.NotificationCenterDelegate uploadDelegate;

    public static String albumDiagnostic(LockedTransferJob job) {
        if (job == null) return null;
        AyuForward running = current == job ? forward : null;
        AlbumStageEvidence probe = running == null ? null : running.albumStage;
        return probe == null ? job.lastAlbumDiagnostic : probe.summary();
    }

    public static boolean isRunning() {
        return current != null;
    }

    public static LockedTransferJob getCurrent() {
        return current;
    }

    public static String getStatus() {
        return status;
    }

    public static String lowSpaceText(long need, long have) {
        return "Low storage: need about " + (need >> 20) + " MB free, have " + (have >> 20) + " MB. Free some space, then Resume.";
    }

    /** Builds a job from the selected messages and starts it. Called from the chat hook. */
    public static LockedTransferJob enqueue(int account, long sourceDialogId, long targetDialogId, int threadId, boolean hideCaption, boolean notify, String title, ArrayList<MessageObject> messages) {
        return enqueue(account, sourceDialogId, targetDialogId, threadId, hideCaption, notify, title, messages, true);
    }

    /** v4.53: reupload=false enqueues a monitored NATIVE forward (unlocked source, keeps "Forwarded from"). */
    public static LockedTransferJob enqueue(int account, long sourceDialogId, long targetDialogId, int threadId, boolean hideCaption, boolean notify, String title, ArrayList<MessageObject> messages, boolean reupload) {
        return enqueue(account, sourceDialogId, targetDialogId, threadId, hideCaption, notify, title, messages, reupload, null);
    }

    public static LockedTransferJob enqueue(int account, long sourceDialogId, long targetDialogId, int threadId,
            boolean hideCaption, boolean notify, String title, ArrayList<MessageObject> messages, boolean reupload, String auditKey) {
        LockedTransferJob job = new LockedTransferJob();
        job.id = Long.toHexString(System.currentTimeMillis()) + Long.toHexString(Utilities.random.nextLong() & 0xffffff);
        job.reupload = reupload;
        job.bulkAuditKey = auditKey;
        job.account = account;
        job.accountOwnerId = UserConfig.getInstance(account).getClientUserId();
        job.sourcePeerKind = dialogKind(account, sourceDialogId);
        job.targetPeerKind = dialogKind(account, targetDialogId);
        job.sourceDialogId = sourceDialogId;
        job.targetDialogId = targetDialogId;
        job.threadId = threadId;
        job.hideCaption = hideCaption;
        job.notify = notify;
        job.title = title == null ? "" : title;
        job.createdAt = System.currentTimeMillis();
        job.sourceHash = hashOf(account, sourceDialogId);
        job.targetHash = hashOf(account, targetDialogId);
        ArrayList<Integer> ids = new ArrayList<>();
        for (MessageObject m : messages) {
            if (m != null && m.messageOwner != null && m.getId() > 0) {
                int rawKind = peerKind(m.messageOwner.peer_id);
                if (job.sourcePeerKind == TransferPeerBinding.UNKNOWN && rawKind != TransferPeerBinding.UNKNOWN
                        && nativeDialog(m.messageOwner, job.accountOwnerId) == sourceDialogId) {
                    job.sourcePeerKind = rawKind;
                }
                ids.add(m.getId());
                job.labels.put(m.getId(), labelFor(m));
            }
        }
        job.setIds(ids);
        LockedTransferStore.add(job);
        if (current == null) {
            seedOwner = job;
            seedCache.clear();
            for (MessageObject m : messages) {
                if (m != null && m.getId() > 0 && m.currentAccount == account && m.messageOwner != null
                        && matchesPeer(job.sourcePeerKind, sourceDialogId, m.messageOwner, job.accountOwnerId)) {
                    seedCache.put(m.getId(), m);
                }
            }
        }
        return job;
    }

    public static long activeOwner(LockedTransferJob job) {
        return job.account >= 0 && job.account < UserConfig.MAX_ACCOUNT_COUNT
                ? UserConfig.getInstance(job.account).getClientUserId() : 0;
    }

    static boolean ownerMatches(LockedTransferJob job) {
        return TransferPeerBinding.ownerMatches(job.accountOwnerId, activeOwner(job));
    }

    private static int dialogKind(int account, long dialogId) {
        if (org.telegram.messenger.DialogObject.isUserDialog(dialogId)) return TransferPeerBinding.USER;
        if (!org.telegram.messenger.DialogObject.isChatDialog(dialogId)) return TransferPeerBinding.UNKNOWN;
        return chatKind(MessagesController.getInstance(account).getChat(-dialogId));
    }

    private static int chatKind(TLRPC.Chat chat) {
        if (ChatObject.isKickedFromChat(chat) || chat.min || chat.left) return TransferPeerBinding.UNKNOWN;
        if (ChatObject.isChannel(chat)) return TransferPeerBinding.CHANNEL;
        return chat instanceof TLRPC.TL_chat ? TransferPeerBinding.GROUP : TransferPeerBinding.UNKNOWN;
    }

    private static int peerKind(TLRPC.Peer peer) {
        if (peer instanceof TLRPC.TL_peerChannel) return TransferPeerBinding.CHANNEL;
        if (peer instanceof TLRPC.TL_peerChat) return TransferPeerBinding.GROUP;
        if (peer instanceof TLRPC.TL_peerUser) return TransferPeerBinding.USER;
        return TransferPeerBinding.UNKNOWN;
    }

    private static long nativeDialog(TLRPC.Message m, long owner) {
        if (m.peer_id == null) return 0;
        if (m.peer_id instanceof TLRPC.TL_peerUser && !m.out && m.peer_id.user_id == owner) {
            return m.from_id instanceof TLRPC.TL_peerUser ? m.from_id.user_id : 0;
        }
        return org.telegram.messenger.DialogObject.getPeerDialogId(m.peer_id);
    }

    private static boolean matchesPeer(int kind, long dialog, TLRPC.Message m, long owner) {
        return TransferPeerBinding.matches(kind, dialog, peerKind(m.peer_id), nativeDialog(m, owner));
    }

    private static long hashOf(int account, long dialogId) {
        if (dialogId < 0) {
            TLRPC.Chat c = MessagesController.getInstance(account).getChat(-dialogId);
            if (c != null) {
                return c.access_hash;
            }
        }
        return 0;
    }

    public static void pause() {
        if (current == null) {
            return;
        }
        stopRequested = true;
        status = "Pausing after the current item...";
        if (forward != null) {
            forward.requestStop();
        }
        changed();
    }

    /** Stops the running transfer and removes the job. Chats and other files are never touched. */
    public static void cancel() {
        if (current == null) {
            return;
        }
        cancelRequested = true;
        stopRequested = true;
        status = "Canceling...";
        if (forward != null) {
            forward.requestStop();
        }
        changed();
    }

    public static void start(LockedTransferJob job, MessageObject preloadedThreadTop) {
        AndroidUtilities.runOnUIThread(() -> startInternal(job, preloadedThreadTop));
    }

    /** Called synchronously on the producer's UI turn, only after adding a new native batch. */
    public static void startFreshNativeTail(LockedTransferJob job, ArrayList<MessageObject> messages) {
        if (current != null) {
            if (current == guardedNativeTail && job.bulkAuditKey != null && job.bulkAuditKey.equals(current.bulkAuditKey)
                    && BulkForwardAudit.canObservePermittedNativeTail(job, messages)) {
                guardedSuccessors.put(job, new ArrayList<>(messages));
            }
            return;
        }
        LockedTransferJob previous = cleanIdleNativePredecessor;
        if (previous == null || job.bulkAuditKey == null
                || !job.bulkAuditKey.equals(previous.bulkAuditKey)) return;
        boolean olderPending = false;
        boolean isQueued = false;
        for (LockedTransferJob other : LockedTransferStore.all()) {
            if (other == job) { isQueued = true; break; }
            if (other != previous && other.isUnfinished()) {
                olderPending = true;
                break;
            }
        }
        boolean pristine = isQueued && !job.ids.isEmpty() && job.count(LockedTransferJob.PENDING) == job.ids.size()
                && job.sentReceipts.isEmpty() && job.firstAttemptAt.isEmpty();
        boolean blocked = job.deliveryHold || job.verifyHold || job.missingGuardHold || job.lastError != null;
        boolean sameRun = job.account == previous.account && job.accountOwnerId == previous.accountOwnerId
                && job.sourceDialogId == previous.sourceDialogId && job.targetDialogId == previous.targetDialogId
                && job.threadId == previous.threadId && job.sourcePeerKind == previous.sourcePeerKind
                && job.targetPeerKind == previous.targetPeerKind;
        if (NativeTailHandoff.eligible(true, sameRun, !job.reupload && !job.project, ownerMatches(job),
                BulkForwardAudit.canObservePermittedNativeTail(job, messages), pristine, blocked, olderPending)) {
            startInternal(job, null, true);
        }
    }

    private static void startInternal(LockedTransferJob job, MessageObject preloadedThreadTop) {
        startInternal(job, preloadedThreadTop, false);
    }

    private static void startInternal(LockedTransferJob job, MessageObject preloadedThreadTop, boolean guarded) {
        ensureUploadObserver();
        if (current != null) {
            android.widget.Toast.makeText(ApplicationLoader.applicationContext, "Queued behind the running transfer. It starts when that one finishes or is paused.", android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (!ownerMatches(job)) {
            job.lastError = job.accountOwnerId == 0
                    ? "Confirm the original account on this older job before resuming."
                    : "The original account for this transfer is not active. Queue unchanged.";
            LockedTransferStore.changed();
            changed();
            return;
        }
        if (job.deliveryHold) {
            job.holdUnconfirmedDelivery();
            LockedTransferStore.changed();
            changed();
            return;
        }
        if (job.hasPending() == false) {
            android.widget.Toast.makeText(ApplicationLoader.applicationContext, "Locked transfer: nothing pending in this job.", android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        cleanIdleNativePredecessor = null;
        guardedNativeTail = guarded ? job : null;
        if (!guarded) guardedSuccessors.clear();
        current = job;
        job.missingGuardHold = false;
        job.missingIds.clear();
        LockedTransferStore.changed();
        cache.clear();
        if (seedOwner == job) {
            cache.putAll(seedCache);
            seedOwner = null;
            seedCache.clear();
        }
        stopRequested = false;
        stoppedOnUncertain = false;
        // v4.59: hold a partial wake lock for the whole job so the download->upload chain
        // keeps running with the screen off (his ROM is aggressive about background work).
        acquireWakeLock();
        cancelRequested = false;
        failStreak = 0;
        autoResumeRetries = 0;
        forwardIsolate = false;
        activeItemLabel = "";
        activeItemPct = -1;
        activeItemDownloading = false;
        job.lastError = null;
        AndroidUtilities.runOnUIThread(itemTicker);
        threadTop = null;
        status = "Checking transfer accounts and chats...";
        startService();
        resolvePeer(job, true, source -> {
            if (current != job) return;
            if (source == null) {
                finish("Could not verify the source chat on the original account. Queue unchanged.");
                return;
            }
            resolvePeer(job, false, target -> {
                if (current != job) return;
                if (target == null) {
                    finish("Could not verify the destination chat on the original account. Queue unchanged.");
                    return;
                }
                job.sourcePeerKind = source.kind;
                job.targetPeerKind = target.kind;
                job.sourceHash = source.hash;
                job.targetHash = target.hash;
                LockedTransferStore.changed();
                if (stopRequested) { step(); return; }
                if (job.threadId == 0) {
                    begin(job);
                } else if (preloadedThreadTop != null && preloadedThreadTop.currentAccount == job.account
                        && preloadedThreadTop.getId() == job.threadId && preloadedThreadTop.messageOwner != null
                        && matchesPeer(target.kind, target.dialog, preloadedThreadTop.messageOwner, job.accountOwnerId)) {
                    threadTop = preloadedThreadTop;
                    begin(job);
                } else {
                    status = "Loading destination topic...";
                    fetch(job, false, java.util.Collections.singletonList(job.threadId), (list, err) -> {
                        if (current != job) return;
                        if (stopRequested) { step(); return; }
                        if (err != null || list.isEmpty()) {
                            finish("Could not verify the destination topic. Queue unchanged.");
                            return;
                        }
                        threadTop = list.get(0);
                        begin(job);
                    });
                }
            });
        });
    }

    private static void begin(LockedTransferJob job) {
        forward = new AyuForward(job.account, threadTop, 0, null, 0, 0, null);
        forward.setCompressOversize(true);
        forward.setTransferOwner(job.accountOwnerId);
        forward.setItemListener(new AyuForward.ItemListener() {
            @Override
            public void onItemStart(MessageObject m) {
                if (forward != null) {
                    forward.lastReceipt = null;
                    forward.lastReceiptForDispatch = false;
                    forward.albumStage = null;
                }
                activeItemId = m.getId();
                // v4.65: album position of this item (albums are always batched whole, so the
                // whole group is in the cache right now).
                long g = m.getGroupId();
                if (g != 0) {
                    int total = 0, pos = 0;
                    int idx = job.indexOf(m.getId());
                    for (int i = 0; i < job.ids.size(); i++) {
                        MessageObject om = cache.get(job.ids.get(i));
                        if (om != null && om.getGroupId() == g) {
                            total++;
                            if (i <= idx) {
                                pos++;
                            }
                        }
                    }
                    activeItemGroupInfo = total > 0 ? "Album item " + pos + "/" + total : "";
                } else {
                    activeItemGroupInfo = "";
                }
                String lbl = job.labels.get(m.getId());
                activeItemLabel = lbl != null ? lbl : labelFor(m);
                activeItemPct = -1;
                activeItemDownloading = false;
                if (progressPhase == null || progressPhase.isEmpty()) {
                    progressPhase = "Preparing";
                }
                job.markInflight(m.getId());
                job.noteAttempt(m.getId());
                LockedTransferStore.changed();
                changed();
            }

            @Override
            public void onItemDone(MessageObject m, int result) {
                activeItemId = 0;
                AlbumStageEvidence observed = forward == null ? null : forward.albumStage;
                if (observed != null) job.lastAlbumDiagnostic = observed.summary();
                boolean acknowledged = result == com.radolyn.ayugram.utils.seq.AyuSequentialUtils.SEND_CONFIRMED;
                com.radolyn.ayugram.utils.seq.AyuSequentialUtils.SendReceipt receipt = forward == null ? null : forward.lastReceipt;
                boolean receiptMatchesDestination = receipt != null && receipt.matchesDestination(job.account,
                        job.accountOwnerId, job.targetPeerKind, job.targetDialogId, job.threadId);
                int destinationId = LockedTransferJob.resolveDeliveryServerId(job.splitMsgId == m.getId(),
                        observed != null ? observed.confirmedServerId() : 0,
                        receipt != null ? receipt.serverId : 0, receiptMatchesDestination);
                boolean sent = acknowledged && job.applyDeliveryEvidence(m.getId(), destinationId,
                        receipt == null ? 0 : receipt.confirmedAt);
                if (acknowledged && !sent) {
                    job.holdUnconfirmedDelivery();
                    if (forward != null) forward.requestStop();
                }
                if (sent) {
                    // Delete-original only on a real server confirmation - never on a timeout.
                    maybeDeleteOriginal(job, m);
                }
                waitingUpload = false;
                detail = "";
                progressPct = -1;
                progressFraction = -1f;
                progressPhase = "";
                activeItemLabel = "";
                activeItemPct = -1;
                activeItemDownloading = false;
                activeItemGroupInfo = "";
                // v4.66: auto-requeue ONLY with per-item flood evidence - the server refused
                // THIS item's exact message id or upload file with a rate limit, so it was
                // provably never sent (no dupe risk) and goes straight back to pending, in
                // order, no fail-streak burn. An unrelated account flood or a generic failure
                // never qualifies; an uncertain outcome is never auto-retried.
                boolean floodRequeued = FloodWaitTracker.shouldRequeueAfterFlood(result, forward != null && forward.lastItemFloodRejected);
                if (result == com.radolyn.ayugram.utils.seq.AyuSequentialUtils.SEND_UNCERTAIN || (acknowledged && !sent)) {
                    job.markUncertain(m.getId());
                    stoppedOnUncertain = true;
                    if (!stopRequested) job.holdUnconfirmedDelivery();
                } else if (floodRequeued) {
                    job.requeueFlood(m.getId());
                } else {
                    job.markDone(m.getId(), sent);
                }
                if (sent) {
                    failStreak = 0;
                    autoResumeRetries = 0;
                } else if (result != com.radolyn.ayugram.utils.seq.AyuSequentialUtils.SEND_UNCERTAIN
                        && !(acknowledged && !sent) && !floodRequeued) {
                    failStreak++;
                }
                LockedTransferStore.changed();
                changed();
            }
        });
        step();
    }

    /**
     * v4.67: verify-before-resend. Items requeued from "uncertain" may already sit in the
     * target chat (their ack was lost, not their upload). The target topic is scanned for
     * copies posted after the item's first attempt; matching items are adopted as SENT with
     * a receipt and never resent, items provably absent are cleared to send, and items we
     * cannot fingerprint (photo/text) are HELD as uncertain - rather one too few than one
     * duplicate. The first held item stops the job in place (strict order kept).
     */
    private static void verifyBeforeSend(final LockedTransferJob job) {
        final ArrayList<Integer> toVerify = new ArrayList<>();
        for (int i = 0; i < job.ids.size(); i++) {
            if (job.states[i] == LockedTransferJob.PENDING && job.verifyIds.contains(job.ids.get(i))) {
                toVerify.add(job.ids.get(i));
            }
        }
        if (toVerify.isEmpty()) {
            step();
            return;
        }
        status = "Checking the target chat for copies first (duplicate protection)...";
        progressPhase = "Verifying";
        progressPct = -1;
        progressFraction = -1f;
        changed();
        fetch(job, true, toVerify, (list, err) -> {
            if (current != job) {
                return;
            }
            if (err != null) {
                finish("Could not reload the uncertain items from the source (" + err + "). Nothing was resent.");
                return;
            }
            for (MessageObject m : list) {
                cache.put(m.getId(), m);
            }
            final ArrayList<TLRPC.Message> found = new ArrayList<>();
            org.telegram.messenger.SendMessagesHelper.getInstance(job.account).collectTargetMedia(job.targetDialogId, job.threadId, new org.telegram.messenger.SendMessagesHelper.BulkForwardDedupe(), found, ok -> {
                if (current != job) {
                    return;
                }
                if (!ownerMatches(job)) { finish("Original account is no longer active. Queue held."); return; }
                if (!Boolean.TRUE.equals(ok)) {
                    // Scan failed: conservative - nothing is resent without the check.
                    finish("Could not check the target chat for copies (scan failed). Nothing was resent - tap Resume to try again.");
                    return;
                }
                boolean clearedAny = false;
                boolean held = false;
                String heldLabel = "";
                for (int id : toVerify) {
                    if (held) {
                        // strict order: items after a held one keep their verify flag and wait
                        break;
                    }
                    MessageObject src = cache.get(id);
                    if (src == null) {
                        // Source message itself is gone - nothing to send or verify; leave it
                        // for the missing guard on the next pass.
                        job.verifyIds.remove(id);
                        continue;
                    }
                    long since = job.createdAt;
                    Long fa = job.firstAttemptAt.get(id);
                    if (fa != null && fa > 0) {
                        since = fa;
                    }
                    int[] match = countTargetMatches(found, src, (int) (since / 1000L) - 120);
                    if (match[0] == 1) {
                        job.adoptVerified(id, match[1], "(verified in target)");
                    } else if (match[0] > 1) {
                        // Ambiguous: adopt the earliest copy - rather one too few than one duplicate.
                        job.adoptVerified(id, match[1], "(assumed present - " + match[0] + " matches, check)");
                    } else if (match[0] == 0) {
                        job.verifyIds.remove(id); // provably absent: cleared to send
                        clearedAny = true;
                    } else {
                        held = true;
                        job.verifyHold = true;
                        String lbl = job.labels.get(id);
                        heldLabel = lbl != null ? lbl : "#" + id;
                        job.verifyIds.remove(id);
                        int idx = job.indexOf(id);
                        if (idx >= 0 && job.states[idx] == LockedTransferJob.PENDING) {
                            job.states[idx] = LockedTransferJob.UNCERTAIN;
                        }
                    }
                }
                progressPhase = "";
                progressPct = -1;
                progressFraction = -1f;
                LockedTransferStore.changed();
                if (held && !clearedAny) {
                    finish("Duplicate check: " + heldLabel + " cannot be verified automatically (photo or text). It stays held - check the target chat, then Remove the job or Resend uncertain to check again. Nothing was resent.");
                    return;
                }
                step();
            });
        });
    }

    /**
     * Counts copies of a source item in the scanned target messages, newest window first.
     * Returns {matches, earliestMessageId}, or {-1, 0} when the item has no reliable
     * fingerprint (photos and text are re-encoded/re-typed on upload, so a copy cannot be
     * proven). Documents match on: size+name, size+duration, or name+duration (the target
     * copy may be compressed, so size alone is not required).
     */
    private static int[] countTargetMatches(ArrayList<TLRPC.Message> found, MessageObject src, int sinceSec) {
        if (src.messageOwner == null || src.messageOwner.media == null || src.messageOwner.media.document == null) {
            return new int[]{-1, 0};
        }
        TLRPC.Document sd = src.messageOwner.media.document;
        String sName = null;
        double sDur = 0;
        for (TLRPC.DocumentAttribute a : sd.attributes) {
            if (a instanceof TLRPC.TL_documentAttributeFilename) {
                sName = a.file_name;
            } else if (a instanceof TLRPC.TL_documentAttributeVideo) {
                sDur = a.duration;
            }
        }
        if (sName == null && sd.size <= 0 && sDur <= 0) {
            return new int[]{-1, 0};
        }
        int count = 0;
        int earliest = 0;
        for (TLRPC.Message m : found) {
            if (m == null || m.date < sinceSec || m.media == null || m.media.document == null) {
                continue;
            }
            TLRPC.Document td = m.media.document;
            String tName = null;
            double tDur = 0;
            for (TLRPC.DocumentAttribute a : td.attributes) {
                if (a instanceof TLRPC.TL_documentAttributeFilename) {
                    tName = a.file_name;
                } else if (a instanceof TLRPC.TL_documentAttributeVideo) {
                    tDur = a.duration;
                }
            }
            boolean nameEq = sName != null && sName.equals(tName);
            boolean sizeEq = sd.size > 0 && sd.size == td.size;
            boolean durEq = sDur > 0 && Math.abs(sDur - tDur) <= 1.0; // encoders shift it slightly on re-compression
            if ((sizeEq && (nameEq || durEq)) || (nameEq && durEq)) {
                count++;
                if (earliest == 0 || m.id < earliest) {
                    earliest = m.id;
                }
            }
        }
        return new int[]{count, earliest};
    }

    private static void step() {
        AndroidUtilities.runOnUIThread(() -> {
            LockedTransferJob job = current;
            if (job == null) {
                return;
            }
            if (stopRequested) {
                if (cancelRequested) {
                    LockedTransferStore.remove(job);
                    finish("Canceled. Parts already sent stay in the target chat.");
                } else {
                    finish("Paused.");
                }
                return;
            }
            if (job.deliveryHold) { finish(LockedTransferJob.DELIVERY_UNCONFIRMED); return; }
            if (!ownerMatches(job)) { finish("Original account is no longer active. Queue held."); return; }
            if (failStreak >= MAX_FAIL_STREAK) {
                autoResumeBatch(job, MAX_FAIL_STREAK + " items in a row could not be sent");
                return;
            }
            // v4.66: rate-limit gate - never dispatch into a known Telegram FLOOD_WAIT.
            // The job waits out the exact duration and continues in order; the fail streak
            // and the ack windows stay untouched because nothing fails while we wait.
            if (FloodWaitTracker.isActive(job.account)) {
                long waitMs = FloodWaitTracker.remainingMs(job.account);
                startFloodTicker();
                AndroidUtilities.runOnUIThread(() -> {
                    if (current == job) {
                        step();
                    }
                }, waitMs + 1000);
                return;
            }
            int first = job.nextPendingIndex(0);
            if (first < 0) {
                finish(null);
                return;
            }
            // v4.67 strict order, generalized: an unresolved uncertain item ANYWHERE before the
            // next pending one blocks the queue - a held duplicate check, an app-restart layout,
            // anything. Nothing after it sends until the user resolves it.
            for (int i = 0; i < first; i++) {
                if (job.states[i] == LockedTransferJob.UNCERTAIN) {
                    finish("Stopped before an unconfirmed item - it may or may not have arrived. Check the target chat, then Resend uncertain: nothing was skipped, everything keeps its order.");
                    return;
                }
            }
            if (!job.reupload) {
                stepNativeForward(job);
                return;
            }
            if (!cache.containsKey(job.ids.get(first))) {
                ArrayList<Integer> want = new ArrayList<>();
                for (int i = first; i < job.ids.size() && want.size() < 100; i++) {
                    if (job.states[i] == LockedTransferJob.PENDING && !cache.containsKey(job.ids.get(i))) {
                        want.add(job.ids.get(i));
                    }
                }
                status = "Loading messages from the source chat...";
                changed();
                fetch(job, true, want, (list, err) -> {
                    if (current != job) {
                        return;
                    }
                    if (err != null) {
                        finish("Could not load source messages (" + err + "). Paused.");
                        return;
                    }
                    HashSet<Integer> got = new HashSet<>();
                    for (MessageObject m : list) {
                        cache.put(m.getId(), m);
                        got.add(m.getId());
                    }
                    // v4.67: mass-missing guard. A few gaps are normal (deleted posts) and are
                    // marked missing honestly; a MASS of empty answers means the source lost
                    // them (auto-delete, expired view-once) or the fetch glitched - either way
                    // the user decides, never a silent 79x "failed".
                    ArrayList<Integer> missing = new ArrayList<>();
                    for (int id : want) {
                        if (!got.contains(id)) {
                            missing.add(id);
                        }
                    }
                    if (missing.size() == want.size() || (missing.size() > 5 && missing.size() * 5 > want.size())) {
                        job.missingGuardHold = true;
                        job.missingIds.clear();
                        job.missingIds.addAll(missing);
                        finish(missing.size() + " of " + want.size() + " source messages came back empty from Telegram - deleted in the source chat, auto-delete, or expired view-once media? Check the source chat, then Resume to try again or Skip missing to continue without them. Nothing was marked failed.");
                        return;
                    }
                    job.missingGuardHold = false;
                    job.missingIds.clear();
                    for (int id : missing) {
                        job.markMissing(id);
                        job.missingMarked++;
                    }
                    LockedTransferStore.changed();
                    step();
                });
                return;
            }
            // v4.67: duplicate protection - an item requeued from "uncertain" is verified
            // against the target chat BEFORE anything is sent again.
            if (job.verifyIds.contains(job.ids.get(first))) {
                verifyBeforeSend(job);
                return;
            }
            long[] groups = new long[job.ids.size()];
            for (int i = 0; i < groups.length; i++) {
                MessageObject m = cache.get(job.ids.get(i));
                groups[i] = m != null ? m.getGroupId() : 0;
            }
            List<Integer> batchIdx = job.nextBatch(groups, 10);
            ArrayList<MessageObject> batch = new ArrayList<>();
            long need = 0;
            for (int i : batchIdx) {
                MessageObject m = cache.get(job.ids.get(i));
                if (m != null) {
                    batch.add(m);
                    need += Math.max(0, m.getSize());
                }
            }
            if (batch.isEmpty()) {
                for (int i : batchIdx) {
                    job.markMissing(job.ids.get(i));
                }
                LockedTransferStore.changed();
                step();
                return;
            }
            long have = freeSpace();
            long required = need + need / 10 + LOW_SPACE_MARGIN;
            long lim = AyuForward.uploadLimitFor(job.account);
            for (MessageObject m : batch) {
                if (m.isVideo() && m.getSize() >= lim) {
                    required += lim;
                    break;
                }
            }
            if (have >= 0 && have < required) {
                finish(lowSpaceText(required, have));
                return;
            }
            // Remember which files already existed, so cleanup only removes what this batch created.
            HashSet<String> preexisting = new HashSet<>();
            for (MessageObject m : batch) {
                File f = pathOf(job.account, m);
                if (f != null && f.exists()) {
                    preexisting.add(f.getAbsolutePath());
                }
            }
            int done = job.count(LockedTransferJob.SENT);
            status = "Sending " + (done + 1) + " of " + job.ids.size() + "...";
            changed();
            forward.forwardMessages(batch, job.targetDialogId, false, job.hideCaption, job.notify, 0, 0, shouldContinue -> {
                job.settleInflight();
                if (forward != null && !job.deliveryHold) {
                    if (cancelRequested) {
                        forward.clearKeepForResume();
                    }
                    forward.deleteTempCopies();
                }
                for (MessageObject m : batch) {
                    int idx = job.indexOf(m.getId());
                    if (idx >= 0 && job.states[idx] == LockedTransferJob.SENT) {
                        File f = pathOf(job.account, m);
                        if (f != null && f.exists() && !preexisting.contains(f.getAbsolutePath())) {
                            try {
                                f.delete();
                            } catch (Throwable e) {
                                FileLog.e(e);
                            }
                        }
                        cache.remove(m.getId());
                    }
                }
                LockedTransferStore.changed();
                if (job.deliveryHold && !cancelRequested) {
                    finish(LockedTransferJob.DELIVERY_UNCONFIRMED);
                    return;
                }
                if (!shouldContinue) {
                    String reason = forward != null ? forward.consumeLastFailureReason() : null;
                    if (stopRequested && cancelRequested) {
                        LockedTransferStore.remove(job);
                        finish("Canceled. Parts already sent stay in the target chat.");
                    } else if (stopRequested) {
                        finish("Paused.");
                    } else if (stoppedOnUncertain) {
                        // v4.65 strict order: NEVER continue past an unconfirmed item. The job
                        // stops here; Resend uncertain requeues it in place, order preserved.
                        finish("Stopped at an unconfirmed item - it may or may not have arrived. Check the chat, then tap Resend uncertain: nothing was skipped, everything keeps its order.");
                    } else {
                        autoResumeBatch(job, reason);
                    }
                    return;
                }
                step();
            });
        });
    }

    /** Opt-in (Locked transfers screen): delete the local copy of the source video after it is confirmed fully sent. */
    private static void maybeDeleteOriginal(LockedTransferJob job, MessageObject m) {
        try {
            if (!ApplicationLoader.applicationContext.getSharedPreferences("locked_transfer", 0)
                    .getBoolean("delete_original_after_sent", false)) {
                return;
            }
            if (m == null || !m.isVideo()) {
                return;
            }
            File f = pathOf(job.account, m);
            long mb = f != null && f.exists() ? (f.length() >> 20) : 0;
            if (f != null && f.exists() && f.delete()) {
                FileLog.d("locked transfer: original deleted after confirmed send (" + mb + " MB)");
                AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(ApplicationLoader.applicationContext,
                        "Original video deleted from this phone.", android.widget.Toast.LENGTH_SHORT).show());
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static File pathOf(int account, MessageObject m) {
        try {
            return FileLoader.getInstance(account).getPathToMessage(m.messageOwner);
        } catch (Throwable e) {
            return null;
        }
    }

    private static long freeSpace() {
        try {
            StatFs fs = new StatFs(ApplicationLoader.getFilesDirFixed().getPath());
            return fs.getAvailableBytes();
        } catch (Throwable e) {
            return -1;
        }
    }

    /**
     * v4.53 monitored NATIVE forward (unlocked sources): sends TL_messages_forwardMessages
     * per batch of <=10 ids and waits for the real server ack before the next batch. Keeps
     * "Forwarded from" (no re-upload). FLOOD_WAIT comes back as an exact error here, so the
     * shared autoResumeBatch waits the precise duration. A batch that fails on another error
     * is retried one id at a time to isolate the bad message, which is then marked failed
     * (skipped) while the rest continues. A lost ack (app kill) leaves items uncertain -
     * never auto-resent, same no-duplicate rule as the locked path.
     */
    private static void stepNativeForward(LockedTransferJob job) {
        final ArrayList<Integer> batch = new ArrayList<>();
        final int limit = forwardIsolate ? 1 : 10;
        for (int i = 0; i < job.states.length && batch.size() < limit; i++) {
            if (job.states[i] == LockedTransferJob.PENDING) {
                batch.add(job.ids.get(i));
            }
        }
        if (batch.isEmpty()) {
            finish(null);
            return;
        }
        for (int id : batch) {
            job.markInflight(id);
        }
        String firstLabel = job.labels.get(batch.get(0));
        activeItemLabel = (firstLabel != null ? firstLabel : "#" + batch.get(0)) + (batch.size() > 1 ? " +" + (batch.size() - 1) : "");
        activeItemPct = -1;
        activeItemDownloading = false;
        progressPhase = "Forwarding (server-side)";
        progressPct = -1;
        progressFraction = -1f;
        int done = job.count(LockedTransferJob.SENT);
        status = "Sending " + (done + 1) + " of " + job.ids.size() + "...";
        LockedTransferStore.changed();
        changed();
        TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
        req.from_peer = MessagesController.getInstance(job.account).getInputPeer(job.sourceDialogId);
        req.to_peer = MessagesController.getInstance(job.account).getInputPeer(job.targetDialogId);
        req.id.addAll(batch);
        for (int i = 0; i < batch.size(); i++) {
            req.random_id.add(Utilities.random.nextLong());
        }
        req.silent = !job.notify || MessagesController.getNotificationsSettings(job.account).getBoolean("silent_" + job.targetDialogId, false);
        req.drop_author = job.hideCaption;
        if (job.threadId != 0) {
            req.top_msg_id = job.threadId;
            req.flags |= 512;
        }
        final boolean audited = BulkForwardAudit.attempted(job.bulkAuditKey, job.account, job.sourceDialogId,
                job.targetDialogId, job.threadId, req);
        ConnectionsManager.getInstance(job.account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (audited && error == null) BulkForwardAudit.received(job.bulkAuditKey, job.account, req, response);
            if (audited && error != null) BulkForwardAudit.nativeWait(!job.reupload, job.bulkAuditKey, job.account,
                    job.sourceDialogId, req.id, error.text, System.currentTimeMillis());
            if (current != job) {
                return;
            }
            if (error == null) {
                // Token-to-ID mapping is not enough without the matching destination message.
                HashMap<Long, Integer> byRandom = new HashMap<>();
                HashMap<Integer, Long> byId = new HashMap<>();
                HashSet<Long> ambiguous = new HashSet<>();
                HashSet<Integer> matchedDestination = new HashSet<>();
                HashSet<Integer> seen = new HashSet<>();
                if (ownerMatches(job) && response instanceof TLRPC.Updates) {
                    boolean forum = ChatObject.isForum(job.account, job.targetDialogId);
                    long expectedTopic = forum && job.threadId == 0 ? 1 : job.threadId;
                    for (TLRPC.Update u : ((TLRPC.Updates) response).updates) {
                        if (u instanceof TL_update.TL_updateMessageID) {
                            TL_update.TL_updateMessageID ack = (TL_update.TL_updateMessageID) u;
                            if (ack.id <= 0 || !req.random_id.contains(ack.random_id)) continue;
                            Integer prior = byRandom.put(ack.random_id, ack.id);
                            Long other = byId.put(ack.id, ack.random_id);
                            if (prior != null && prior != ack.id) ambiguous.add(ack.random_id);
                            if (other != null && other != ack.random_id) {
                                ambiguous.add(other);
                                ambiguous.add(ack.random_id);
                            }
                            continue;
                        }
                        TLRPC.Message m = u instanceof TL_update.TL_updateNewMessage
                                ? ((TL_update.TL_updateNewMessage) u).message
                                : u instanceof TL_update.TL_updateNewChannelMessage
                                ? ((TL_update.TL_updateNewChannelMessage) u).message : null;
                        if (m == null || m instanceof TLRPC.TL_messageEmpty || m.id <= 0) continue;
                        long topic = forum ? MessageObject.getTopicId(job.account, m, true) : 0;
                        if (!seen.add(m.id)) matchedDestination.remove(m.id);
                        else if (m.out && topic == expectedTopic
                                && matchesPeer(job.targetPeerKind, job.targetDialogId, m, job.accountOwnerId)) {
                            matchedDestination.add(m.id);
                        }
                    }
                }
                long nowAck = System.currentTimeMillis();
                for (int i = 0; i < batch.size(); i++) {
                    long random = req.random_id.get(i);
                    Integer mapped = byRandom.get(random);
                    int verified = mapped != null && !ambiguous.contains(random) && matchedDestination.contains(mapped) ? mapped : 0;
                    job.applyDeliveryEvidence(batch.get(i), verified, nowAck);
                }
                if (job.deliveryHold) {
                    finish(LockedTransferJob.DELIVERY_UNCONFIRMED);
                    return;
                }
                forwardIsolate = false;
                failStreak = 0;
                autoResumeRetries = 0;
                activeItemLabel = "";
                progressPhase = "";
                LockedTransferStore.changed();
                changed();
                step();
                return;
            }
            if (error.text != null && error.text.startsWith("FLOOD_WAIT_")) {
                // rejected before sending - nothing was delivered, so the batch goes back to
                // pending and the shared auto-resume waits the exact requested duration
                job.requeueInflight();
                autoResumeBatch(job, error.text);
                return;
            }
            if (batch.size() > 1) {
                job.requeueInflight();
                forwardIsolate = true;
                LockedTransferStore.changed();
                step();
                return;
            }
            // single id definitively rejected (deleted at source, expired media, restricted) -
            // mark it failed (skipped) and continue; not transient, so no auto-resume spin
            for (int id : batch) {
                job.markDone(id, false);
            }
            forwardIsolate = false;
            job.lastError = error.text;
            LockedTransferStore.changed();
            changed();
            step();
        }));
    }

    /**
     * Rate limits (FLOOD_WAIT) and timeouts end a batch without the user asking.
     * Wait and resume the job automatically instead of stopping it: a FLOOD_WAIT is
     * honored for its requested duration, other failures back off (15 s up to 4 min).
     * Items that failed during the interrupted batch become pending again; confirmed
     * and uncertain items are untouched, and the job keeps its place. After
     * MAX_AUTO_RESUME resumes without any progress the job pauses as before.
     */
    private static void autoResumeBatch(LockedTransferJob job, String reason) {
        if (job.deliveryHold) { finish(LockedTransferJob.DELIVERY_UNCONFIRMED); return; }
        if (autoResumeRetries >= MAX_AUTO_RESUME) {
            finish((reason != null && reason.length() > 0 ? reason + " - " : "") + "Auto-resumed " + MAX_AUTO_RESUME + " times without progress. Paused.");
            return;
        }
        autoResumeRetries++;
        int delaySec;
        String why;
        if (reason != null && reason.contains("FLOOD_WAIT_")) {
            int idx = reason.indexOf("FLOOD_WAIT_") + "FLOOD_WAIT_".length();
            StringBuilder digits = new StringBuilder();
            while (idx < reason.length() && Character.isDigit(reason.charAt(idx))) {
                digits.append(reason.charAt(idx));
                idx++;
            }
            int n = digits.length() > 0 ? Utilities.parseInt(digits.toString()) : 0;
            delaySec = Math.max(1, n) + 1;
            // v4.66: tell the shared tracker too, so the card and the send waiters see it.
            FloodWaitTracker.note(job.account, reason, "forward");
            startFloodTicker();
            why = "Telegram asked to wait " + delaySec + " s";
        } else if (FloodWaitTracker.isActive(job.account)) {
            // v4.66: the failure reason is generic, but a rate limit is known-active (e.g. an
            // upload part was rejected): wait out the flood instead of a blind 15 s backoff.
            delaySec = FloodWaitTracker.remainingSeconds(job.account) + 1;
            startFloodTicker();
            why = "Telegram rate limit";
        } else {
            delaySec = Math.min(240, 15 << Math.min(autoResumeRetries - 1, 4));
            why = "Connection problem or timeout";
        }
        job.settleInflight();
        for (int i = 0; i < job.states.length; i++) {
            if (job.states[i] == LockedTransferJob.FAILED) {
                job.states[i] = LockedTransferJob.PENDING;
            }
        }
        failStreak = 0;
        job.lastError = null;
        status = why + ". Auto-resume " + autoResumeRetries + " of " + MAX_AUTO_RESUME + " in " + delaySec + " s - the job keeps its place.";
        LockedTransferStore.changed();
        changed();
        AndroidUtilities.runOnUIThread(() -> {
            if (current == job) {
                step();
            }
        }, delaySec * 1000L);
    }

    // v4.66: while a known rate limit is active the card shows the remaining time,
    // refreshed every second. Stops itself when the flood expires or the job ends.
    private static boolean floodTickerOn;
    private static final Runnable floodTicker = new Runnable() {
        @Override
        public void run() {
            LockedTransferJob job = current;
            if (job == null || !FloodWaitTracker.isActive(job.account)) {
                floodTickerOn = false;
                return;
            }
            status = FloodWaitTracker.describe(job.account);
            changed();
            AndroidUtilities.runOnUIThread(this, 1000);
        }
    };

    private static void startFloodTicker() {
        if (floodTickerOn) {
            return;
        }
        floodTickerOn = true;
        AndroidUtilities.runOnUIThread(floodTicker);
    }

    private static android.os.PowerManager.WakeLock wakeLock;

    @android.annotation.SuppressLint("WakelockTimeout")
    private static void acquireWakeLock() {
        try {
            releaseWakeLock();
            android.os.PowerManager pm = (android.os.PowerManager) ApplicationLoader.applicationContext.getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "roidgram:locked-transfer");
            wakeLock.acquire();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        wakeLock = null;
    }

    private static void finish(String error) {
        releaseWakeLock();
        LockedTransferJob job = current;
        if (job != null) {
            job.settleInflight();
            job.lastError = job.deliveryHold ? LockedTransferJob.DELIVERY_UNCONFIRMED : error;
            LockedTransferStore.changed();
        }
        if (forward != null) {
            forward.setItemListener(null);
            forward.dispose();
        }
        forward = null;
        cleanIdleNativePredecessor = error == null && job != null && !job.reupload && !job.project
                && job.bulkAuditKey != null && !job.ids.isEmpty() && !job.deliveryHold && !job.verifyHold
                && !job.missingGuardHold && ownerMatches(job)
                && job.verifiedDeliveryCount() == job.ids.size() ? job : null;
        current = null;
        cache.clear();
        activeItemId = 0;
        activeItemLabel = "";
        activeItemPct = -1;
        activeItemDownloading = false;
        activeItemGroupInfo = "";
        status = error == null ? "Done." : error;
        if (error != null) {
            final String shown = "Locked transfer stopped: " + error;
            AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(ApplicationLoader.applicationContext, shown, android.widget.Toast.LENGTH_LONG).show());
        }
        stopService();
        changed();
        boolean guardedCompletion = job != null && job == guardedNativeTail;
        guardedNativeTail = null;
        if (guardedCompletion) {
            if (cleanIdleNativePredecessor == null) {
                guardedSuccessors.clear();
                return;
            }
            java.util.Iterator<java.util.Map.Entry<LockedTransferJob, ArrayList<MessageObject>>> it = guardedSuccessors.entrySet().iterator();
            if (it.hasNext()) {
                java.util.Map.Entry<LockedTransferJob, ArrayList<MessageObject>> entry = it.next();
                LockedTransferJob next = entry.getKey();
                ArrayList<MessageObject> messages = entry.getValue();
                it.remove();
                startFreshNativeTail(next, messages);
                if (current == null) guardedSuccessors.clear();
            }
            return;
        }
        if (error == null) {
            for (LockedTransferJob next : LockedTransferStore.all()) {
                if (next != job && !next.deliveryHold && next.hasPending() && next.lastError == null && ownerMatches(next)) {
                    startInternal(next, null);
                    break;
                }
            }
        }
    }

    private static boolean autoResumed;

    /**
     * v4.61: app-start hook - resume a job that was running when the process died.
     * Pending + no error + logged-in account means it was interrupted; a user-paused
     * job carries lastError and is left for the one-tap Resume button. Retries on
     * later calls until something actually starts (account may not be ready yet).
     */
    public static void resumeInterrupted() {
        if (autoResumed || isRunning()) {
            return;
        }
        for (LockedTransferJob next : LockedTransferStore.all()) {
            if (!next.deliveryHold && next.hasPending() && next.lastError == null && ownerMatches(next)) {
                autoResumed = true;
                start(next, null);
                break;
            }
        }
    }

    /** Called by the service when the system stops it (for example the dataSync time limit). */
    public static void onServiceTimeout() {
        AndroidUtilities.runOnUIThread(() -> {
            if (current != null) {
                stopRequested = true;
                if (forward != null) {
                    forward.requestStop();
                }
                current.lastError = "Android stopped the background service (time limit). Tap Resume.";
            }
        });
    }

    private static void changed() {
        AndroidUtilities.runOnUIThread(() -> {
            LockedTransferService.update();
            if (listener != null) {
                listener.onChanged();
            }
        });
    }

    private static void startService() {
        try {
            Context c = ApplicationLoader.applicationContext;
            Intent i = new Intent(c, LockedTransferService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void stopService() {
        try {
            Context c = ApplicationLoader.applicationContext;
            c.stopService(new Intent(c, LockedTransferService.class));
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public interface FetchCallback {
        void done(ArrayList<MessageObject> list, String error);
    }

    private static final class BoundPeer {
        final int kind;
        final long dialog, hash;
        BoundPeer(int kind, long dialog, long hash) { this.kind = kind; this.dialog = dialog; this.hash = hash; }
    }

    private static void resolvePeer(LockedTransferJob job, boolean source, Utilities.Callback<BoundPeer> result) {
        long dialog = source ? job.sourceDialogId : job.targetDialogId;
        int savedKind = source ? job.sourcePeerKind : job.targetPeerKind;
        if (!ownerMatches(job)) { result.run(null); return; }
        if (org.telegram.messenger.DialogObject.isUserDialog(dialog)) {
            int kind = TransferPeerBinding.resolve(savedKind, TransferPeerBinding.USER, dialog, 0);
            result.run(kind == TransferPeerBinding.UNKNOWN ? null : new BoundPeer(kind, dialog, 0));
            return;
        }
        if (!org.telegram.messenger.DialogObject.isChatDialog(dialog)) { result.run(null); return; }
        MessagesController controller = MessagesController.getInstance(job.account);
        TLRPC.Chat live = controller.getChat(-dialog);
        if (live != null && !live.min) {
            completePeer(job, dialog, savedKind, live, result);
            return;
        }
        MessagesStorage storage = MessagesStorage.getInstance(job.account);
        storage.getStorageQueue().postRunnable(() -> {
            TLRPC.Chat stored = storage.getChat(-dialog);
            AndroidUtilities.runOnUIThread(() -> {
                if (!ownerMatches(job) || current != job) { result.run(null); return; }
                TLRPC.Chat latest = controller.getChat(-dialog);
                if (latest != null && !latest.min) {
                    completePeer(job, dialog, savedKind, latest, result);
                } else {
                    completePeer(job, dialog, savedKind, stored, peer -> {
                        if (peer != null) controller.putChat(stored, true);
                        result.run(peer);
                    });
                }
            });
        });
    }

    private static void completePeer(LockedTransferJob job, long dialog, int savedKind, TLRPC.Chat chat,
                                     Utilities.Callback<BoundPeer> result) {
        if (!ownerMatches(job) || chat == null || chat.id != -dialog) { result.run(null); return; }
        long hash = chat.access_hash;
        int kind = TransferPeerBinding.resolve(savedKind, chatKind(chat), dialog, hash);
        result.run(kind == TransferPeerBinding.UNKNOWN ? null : new BoundPeer(kind, dialog, hash));
    }

    private static void fetch(LockedTransferJob job, boolean source, List<Integer> ids, FetchCallback cb) {
        if (current != job) return;
        if (stopRequested) { step(); return; }
        if (!ownerMatches(job)) { cb.done(null, "original account is not active"); return; }
        resolvePeer(job, source, peer -> {
            if (current != job) return;
            if (stopRequested) { step(); return; }
            if (peer == null || !ownerMatches(job)) { cb.done(null, "chat identity or access could not be verified"); return; }
            fetchBound(job, source, peer, ids, cb);
        });
    }

    private static void fetchBound(LockedTransferJob job, boolean source, BoundPeer peer, List<Integer> ids, FetchCallback cb) {
        TLObject req;
        if (peer.kind == TransferPeerBinding.CHANNEL) {
            TLRPC.TL_channels_getMessages r = new TLRPC.TL_channels_getMessages();
            TLRPC.TL_inputChannel channel = new TLRPC.TL_inputChannel();
            channel.channel_id = -peer.dialog;
            channel.access_hash = peer.hash;
            r.channel = channel;
            r.id.addAll(ids);
            req = r;
        } else {
            TLRPC.TL_messages_getMessages r = new TLRPC.TL_messages_getMessages();
            r.id.addAll(ids);
            req = r;
        }
        final HashSet<Integer> requested = new HashSet<>(ids);
        ConnectionsManager.getInstance(job.account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (current != job) return;
            if (stopRequested) { step(); return; }
            if (!ownerMatches(job)) { cb.done(null, "original account is not active"); return; }
            if (error != null) {
                int wait = FloodWaitTracker.parseSeconds(error.text);
                if (wait > 0) {
                    AndroidUtilities.runOnUIThread(() -> fetch(job, source, ids, cb), (wait + 1L) * 1000L);
                    return;
                }
                cb.done(null, error.text != null ? error.text : "Telegram rejected the request");
                return;
            }
            if (!(response instanceof TLRPC.messages_Messages) || response instanceof TLRPC.TL_messages_messagesNotModified) { cb.done(null, "unexpected response"); return; }
            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
            HashSet<Integer> seen = new HashSet<>();
            for (TLRPC.Message m : res.messages) {
                if (m == null || !TransferPeerBinding.acceptResult(requested, seen, m.id,
                        m instanceof TLRPC.TL_messageEmpty, peer.kind, peer.dialog,
                        peerKind(m.peer_id), nativeDialog(m, job.accountOwnerId))) {
                    cb.done(null, "Telegram returned a message that did not match the requested chat or IDs");
                    return;
                }
            }
            if ((peer.kind == TransferPeerBinding.CHANNEL) != (res instanceof TLRPC.TL_messages_channelMessages)) {
                cb.done(null, "response did not match the requested peer type");
                return;
            }
            MessagesController.getInstance(job.account).putUsers(res.users, false);
            MessagesController.getInstance(job.account).putChats(res.chats, false);
            ArrayList<MessageObject> out = new ArrayList<>();
            for (TLRPC.Message m : res.messages) {
                if (!(m instanceof TLRPC.TL_messageEmpty)) {
                    m.dialog_id = peer.dialog;
                    out.add(new MessageObject(job.account, m, false, false));
                }
            }
            cb.done(out, null);
        }));
    }
}
