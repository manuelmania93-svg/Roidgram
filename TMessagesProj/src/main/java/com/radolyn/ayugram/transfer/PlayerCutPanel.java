package com.radolyn.ayugram.transfer;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.MediaStore;
import androidx.core.content.FileProvider;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.ui.Components.VideoTimelinePlayView;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;

/**
 * In-player scissors panel (v4.25): pick A and B precisely (typed h:mm:ss fields,
 * -/+1 frame and -/+1 s buttons, or "set at playhead"), cut Fast (lossless, keyframe
 * snap) or Exact (re-encode of just the range, Telegram HD defaults), save the result
 * to Movies/Roidgram, then Open/Share it or send it to a chat through the app's own
 * share flow (v4.26). The original video is never touched and nothing is uploaded
 * automatically - the send only happens after the user picks a chat.
 */
public class PlayerCutPanel extends FrameLayout {

    public interface Delegate {
        /** Current playhead position in microseconds, -1 when unknown. */
        long getPlayheadUs();
        void seekToUs(long us);
        void pauseVideo();
        void closeCutPanel();
    }

    private static final int BG = 0xF21C1C1E;
    private static final int BOX = 0xFF303036;
    private static final int ACCENT = 0xFF3390EC;
    private static final int WHITE = 0xFFF5F5F5;
    private static final int GRAY = 0xFF969BA2;
    private static final int GREEN = 0xFF34C759;

    private Delegate delegate;

    private EditText aField;
    private EditText bField;
    private TextView statusLine;
    private TextView fastBtn;
    private TextView exactBtn;
    private TextView cutBtn;
    private TextView sendBtn;
    private TextView cancelBtn;
    private TextView openBtn;
    private TextView shareBtn;
    private TextView frameHint;
    private LinearLayout actionRow;
    private LinearLayout resultRow;
    /** v4.28: in "Don't keep on phone" mode the cut stays this temp cache file until the panel closes. */
    private File tempResultFile;
    private VideoTimelinePlayView timeline;

    private String path;
    // Roidgram v4.33: when the video is not on the phone yet and the opt-in partial-download
    // switch is ON, the panel opens with path == null and downloads only the cut range when
    // Cut is pressed (v4.31 RangeCutDownloader), with a full download as the fallback.
    private int pendingAccount = -1;
    private org.telegram.messenger.MessageObject pendingMessage;

    public void setPendingSource(int account, org.telegram.messenger.MessageObject message) {
        pendingAccount = account;
        pendingMessage = message;
    }
    private long durationUs = -1;
    private int fps = 30;
    private String outBase = "video";
    private long aUs;
    private long bUs;
    private boolean exact;
    private boolean cutting;
    private boolean syncing;
    private Uri resultUri;

    public PlayerCutPanel(Context context) {
        super(context);
        build();
    }

    public void setDelegate(Delegate d) {
        delegate = d;
    }

    private int dp(int v) {
        return AndroidUtilities.dp(v);
    }

    private TextView label(String s, float size, int color, boolean bold) {
        TextView t = new TextView(getContext());
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    private TextView chip(String s) {
        TextView t = new TextView(getContext());
        t.setText(s);
        t.setTextSize(13);
        t.setTextColor(WHITE);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundColor(BOX);
        t.setPadding(dp(4), 0, dp(4), 0);
        return t;
    }

    private void build() {
        setBackgroundColor(BG);
        setPadding(dp(16), dp(10), dp(16), dp(14));
        LinearLayout col = new LinearLayout(getContext());
        col.setOrientation(LinearLayout.VERTICAL);
        addView(col, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        col.addView(label("Cut this video", 17, WHITE, true));
        TextView sub = label("Type A and B, or set them at the playhead", 12, GRAY, false);
        sub.setPadding(0, 0, 0, dp(8));
        col.addView(sub);

        aField = timeRow(col, "A");
        bField = timeRow(col, "B");

        LinearLayout setRow = new LinearLayout(getContext());
        setRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView setA = chip("Set A = playhead");
        TextView setB = chip("Set B = playhead");
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, dp(36), 1f);
        sl.rightMargin = dp(8);
        setRow.addView(setA, sl);
        setRow.addView(setB, new LinearLayout.LayoutParams(0, dp(36), 1f));
        col.addView(setRow);
        setA.setOnClickListener(v -> setFromPlayhead(true));
        setB.setOnClickListener(v -> setFromPlayhead(false));

        frameHint = label("1f = one frame (1/30 s). The strip below mirrors A/B.", 11, GRAY, false);
        frameHint.setPadding(0, dp(4), 0, dp(2));
        col.addView(frameHint);

        timeline = new VideoTimelinePlayView(getContext());
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(58));
        tl.topMargin = dp(4);
        tl.bottomMargin = dp(8);
        col.addView(timeline, tl);
        timeline.setDelegate(new VideoTimelinePlayView.VideoTimelineViewDelegate() {
            @Override
            public void onLeftProgressChanged(float progress) {
                if (syncing || durationUs <= 0) return;
                aUs = (long) (progress * durationUs);
                syncFields();
            }

            @Override
            public void onRightProgressChanged(float progress) {
                if (syncing || durationUs <= 0) return;
                bUs = (long) (progress * durationUs);
                syncFields();
            }

            @Override
            public void onPlayProgressChanged(float progress) {
                if (durationUs > 0 && delegate != null) {
                    delegate.seekToUs((long) (progress * durationUs));
                }
            }

            @Override
            public void didStartDragging(int type) {
            }

            @Override
            public void didStopDragging(int type) {
            }
        });

        LinearLayout modeRow = new LinearLayout(getContext());
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        fastBtn = chip("Fast");
        exactBtn = chip("Exact");
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, dp(36), 1f);
        ml.rightMargin = dp(8);
        modeRow.addView(fastBtn, ml);
        modeRow.addView(exactBtn, new LinearLayout.LayoutParams(0, dp(36), 1f));
        col.addView(modeRow);
        fastBtn.setOnClickListener(v -> setExact(false));
        exactBtn.setOnClickListener(v -> setExact(true));

        TextView modeNote = label("Fast: lossless, snaps to keyframes (snapped times shown in the result). Exact: frame-accurate re-encode at ORIGINAL quality (resolution, fps, near-source bitrate; refuses with a message if the phone cannot encode it).", 11, GRAY, false);
        modeNote.setPadding(0, dp(4), 0, dp(6));
        col.addView(modeNote);

        statusLine = label("", 13, WHITE, false);
        statusLine.setPadding(0, 0, 0, dp(6));
        col.addView(statusLine);

        // v4.28: opt-in "Don't keep on phone". Default OFF - the cut is saved to
        // Movies/Roidgram as before unless he turns this on.
        final android.widget.CheckBox noKeepBox = new android.widget.CheckBox(getContext());
        noKeepBox.setText("Don't keep on phone: temp only, deleted when this panel closes");
        noKeepBox.setTextColor(GRAY);
        noKeepBox.setTextSize(12);
        noKeepBox.setChecked(noKeep());
        noKeepBox.setOnCheckedChangeListener((b, on) -> getContext().getSharedPreferences("locked_transfer", 0).edit().putBoolean("cut_no_keep", on).apply());
        col.addView(noKeepBox);

        actionRow = new LinearLayout(getContext());
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        cancelBtn = chip("Cancel");
        cutBtn = chip("Cut");
        cutBtn.setTextColor(0xFF0A0A0A);
        cutBtn.setBackgroundColor(ACCENT);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, dp(42), 1f);
        cl.rightMargin = dp(8);
        actionRow.addView(cancelBtn, cl);
        actionRow.addView(cutBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        col.addView(actionRow);

        resultRow = new LinearLayout(getContext());
        resultRow.setOrientation(LinearLayout.HORIZONTAL);
        openBtn = chip("Open");
        shareBtn = chip("Share");
        sendBtn = chip("Send to chat");
        sendBtn.setTextColor(0xFF0A0A0A);
        sendBtn.setBackgroundColor(ACCENT);
        TextView doneBtn = chip("Done");
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(0, dp(42), 1f);
        rl.rightMargin = dp(8);
        LinearLayout.LayoutParams rl2 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        rl2.rightMargin = dp(8);
        LinearLayout.LayoutParams rl3 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        rl3.rightMargin = dp(8);
        resultRow.addView(openBtn, rl);
        resultRow.addView(shareBtn, rl2);
        resultRow.addView(sendBtn, rl3);
        resultRow.addView(doneBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        resultRow.setVisibility(GONE);
        col.addView(resultRow);

        cancelBtn.setOnClickListener(v -> hidePanel());
        doneBtn.setOnClickListener(v -> hidePanel());
        openBtn.setOnClickListener(v -> openResult(false));
        shareBtn.setOnClickListener(v -> openResult(true));
        sendBtn.setOnClickListener(v -> sendToChat());
        cutBtn.setOnClickListener(v -> startCut());
        setVisibility(GONE);
    }

    private EditText timeRow(LinearLayout col, String lab) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = label(lab, 15, ACCENT, true);
        l.setPadding(0, 0, dp(8), 0);
        row.addView(l);
        final EditText f = new EditText(getContext());
        f.setTextColor(WHITE);
        f.setTextSize(15);
        f.setBackgroundColor(BOX);
        f.setSingleLine(true);
        f.setPadding(dp(8), 0, dp(8), 0);
        f.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(dp(92), dp(36));
        fl.rightMargin = dp(6);
        row.addView(f, fl);
        f.setOnFocusChangeListener((v, has) -> {
            if (!has) {
                applyField(lab.equals("A"));
            }
        });
        final boolean isA = lab.equals("A");
        String[] caps = {"-1f", "-1s", "+1s", "+1f"};
        final long[] steps = {0, -1_000_000L, 1_000_000L, 0};
        for (int i = 0; i < caps.length; i++) {
            TextView c = chip(caps[i]);
            final int idx = i;
            c.setOnClickListener(v -> {
                long step = steps[idx] != 0 ? steps[idx] : (idx == 0 ? -frameUs() : frameUs());
                nudge(isA, step);
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(36), 1f);
            if (idx < caps.length - 1) {
                clp.rightMargin = dp(6);
            }
            row.addView(c, clp);
        }
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rl.bottomMargin = dp(6);
        col.addView(row, rl);
        return f;
    }

    private long frameUs() {
        return Math.max(1, 1_000_000L / Math.max(1, fps));
    }

    private void setExact(boolean e) {
        exact = e;
        fastBtn.setBackgroundColor(e ? BOX : ACCENT);
        exactBtn.setBackgroundColor(e ? ACCENT : BOX);
    }

    private void setFromPlayhead(boolean isA) {
        if (delegate == null) {
            return;
        }
        long p = delegate.getPlayheadUs();
        if (p < 0) {
            toast("No playhead position yet - play the video a moment.");
            return;
        }
        if (isA) {
            aUs = clamp(p);
        } else {
            bUs = clamp(p);
        }
        syncFields();
        syncHandles();
    }

    private void nudge(boolean isA, long stepUs) {
        if (durationUs <= 0) {
            return;
        }
        if (isA) {
            aUs = clamp(aUs + stepUs);
        } else {
            bUs = clamp(bUs + stepUs);
        }
        syncFields();
        syncHandles();
    }

    private long clamp(long us) {
        if (durationUs <= 0) {
            return Math.max(0, us);
        }
        return Math.max(0, Math.min(us, durationUs));
    }

    private void applyField(boolean isA) {
        if (syncing) {
            return;
        }
        String s = (isA ? aField : bField).getText().toString().trim();
        long v = parseTime(s);
        if (v < 0) {
            toast("Enter a time like 0:42:10");
            syncFields();
            return;
        }
        if (isA) {
            aUs = clamp(v);
        } else {
            bUs = clamp(v);
        }
        syncFields();
        syncHandles();
    }

    private void syncFields() {
        syncing = true;
        aField.setText(fmtTime(aUs));
        bField.setText(fmtTime(bUs));
        syncing = false;
    }

    private void syncHandles() {
        if (durationUs <= 0) {
            return;
        }
        syncing = true;
        timeline.setLeftProgress(aUs / (float) durationUs);
        timeline.setRightProgress(bUs / (float) durationUs);
        syncing = false;
    }

    private static long parseTime(String s) {
        if (s == null || s.isEmpty()) {
            return -1;
        }
        String[] p = s.split(":");
        if (p.length > 3) {
            return -1;
        }
        try {
            long sec = 0;
            for (String part : p) {
                if (part.isEmpty() || part.length() > 2 && p.length > 1) {
                    return -1;
                }
                sec = sec * 60 + Long.parseLong(part);
            }
            return sec * 1_000_000L;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String fmtTime(long us) {
        long s = Math.max(0, us / 1_000_000L);
        return (s / 3600) + ":" + String.format("%02d:%02d", (s / 60) % 60, s % 60);
    }

    /** Opens the panel for a local video file, or with videoPath == null for a video that is
     *  not downloaded yet (v4.33, opt-in). durationUs <= 0 = probe it / read the document. */
    public void showFor(String videoPath, long durationUsHint, String displayBase) {
        path = videoPath;
        outBase = displayBase == null || displayBase.isEmpty() ? "video" : displayBase;
        durationUs = durationUsHint;
        if (durationUs <= 0 && path != null) {
            probe();
        }
        if (durationUs <= 0 && pendingMessage != null) {
            double docDur = pendingMessage.getDuration();
            if (docDur > 0) {
                durationUs = (long) (docDur * 1_000_000L);
            }
        }
        if (durationUs <= 0) {
            toast("Cannot read this video's length yet - play it once, then try again.");
            return;
        }
        aUs = 0;
        bUs = durationUs;
        setExact(false);
        cutting = false;
        resultUri = null;
        tempResultFile = null;
        sweepTempCuts();
        resultRow.setVisibility(GONE);
        actionRow.setVisibility(VISIBLE);
        statusLine.setText("Length " + fmtTime(durationUs) + ". A and B default to the whole video.");
        if (path != null) {
            frameHint.setText("1f = one frame (1/" + Math.max(1, fps) + " s). The strip below mirrors A/B.");
        } else {
            frameHint.setText("1f = one frame (1/" + Math.max(1, fps) + " s). No preview strip - the video is not on the phone yet; only the cut part gets downloaded.");
        }
        syncFields();
        if (path != null) {
            timeline.setVideoPath(path, 0, 0f, 1f, -1);
        } else {
            // no preview frames without the file, but keep the A/B handles draggable
            timeline.clearVideo();
            syncHandles();
        }
        setVisibility(VISIBLE);
        bringToFront();
    }

    private void probe() {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            if (path == null) {
                return;
            }
            ex.setDataSource(path);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(android.media.MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) {
                    continue;
                }
                if (mf.containsKey(android.media.MediaFormat.KEY_DURATION)) {
                    durationUs = mf.getLong(android.media.MediaFormat.KEY_DURATION);
                }
                if (mf.containsKey(android.media.MediaFormat.KEY_FRAME_RATE)) {
                    fps = mf.getInteger(android.media.MediaFormat.KEY_FRAME_RATE);
                }
                break;
            }
        } catch (Throwable t) {
            FileLog.e(t);
        } finally {
            ex.release();
        }
    }

    public void hidePanel() {
        hideKeyboard();
        if (tempResultFile != null) {
            tempResultFile.delete();
            tempResultFile = null;
        }
        setVisibility(GONE);
        if (delegate != null) {
            delegate.closeCutPanel();
        }
    }

    private boolean noKeep() {
        return getContext().getSharedPreferences("locked_transfer", 0).getBoolean("cut_no_keep", false);
    }

    /** Deletes leftover temp cuts older than 6 h (e.g. after an app kill mid-upload).
     *  v4.38: sweeps both cache dirs - cuts up to v4.37 lived in the internal cache,
     *  newer ones live in the external cache so the send pipeline accepts them. */
    private void sweepTempCuts() {
        try {
            long now = System.currentTimeMillis();
            for (File dir : new File[]{getContext().getCacheDir(), AndroidUtilities.getCacheDir()}) {
                File[] files = dir == null ? null : dir.listFiles();
                if (files == null) {
                    continue;
                }
                for (File f : files) {
                    if (f != null && f.getName().startsWith("pcut_") && now - f.lastModified() > 6L * 3600L * 1000L) {
                        f.delete();
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    public boolean isCutting() {
        return cutting;
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(getWindowToken(), 0);
        }
    }

    private void startCut() {
        if (cutting) {
            return;
        }
        applyField(true);
        applyField(false);
        if (bUs - aUs < 1_000_000L) {
            toast("The range must be at least 1 second.");
            return;
        }
        if (delegate != null) {
            delegate.pauseVideo();
        }
        hideKeyboard();
        cutting = true;
        setButtonsEnabled(false);
        final long s = aUs;
        final long e = bUs;
        final boolean ex = exact;
        // v4.38: the result MUST live in the external cache. The send pipeline refuses
        // app-private files (copyFileToCache's isInternalUri(fd) check), so a "Don't keep
        // on phone" cut handed over from /data/data became "Unsupported attachment".
        final File out = new File(AndroidUtilities.getCacheDir(), "pcut_" + System.currentTimeMillis() + ".mp4");
        statusLine.setText(ex ? "Cutting " + fmtTime(s) + " - " + fmtTime(e) + " (Exact, re-encoding)..." : "Cutting " + fmtTime(s) + " - " + fmtTime(e) + " (Fast, lossless)...");
        new Thread(() -> {
          try {
            String srcPath = path;
            String srcPathFailDetail = null;
            File rangeTmp = null;
            if ((srcPath == null || !new File(srcPath).exists()) && pendingMessage != null) {
                // v4.33: fetch only the cut range (sparse file at true offsets, cut with the
                // original A/B times); on any failure fall back to a full download.
                final int account = pendingAccount >= 0 ? pendingAccount : org.telegram.messenger.UserConfig.selectedAccount;
                final File rt = new File(getContext().getCacheDir(), "pcut_range_" + System.currentTimeMillis() + ".mp4");
                rangeTmp = rt;
                AndroidUtilities.runOnUIThread(() -> statusLine.setText("Downloading only the cut range " + fmtTime(s) + " - " + fmtTime(e) + "..."));
                com.radolyn.ayugram.transfer.RangeCutDownloader.Result rr = com.radolyn.ayugram.transfer.RangeCutDownloader.fetch(account, pendingMessage, s, e, rt);
                if (rr != null && rr.ok && rr.file != null && rr.file.exists()) {
                    srcPath = rr.file.getAbsolutePath();
                } else {
                    if (rt.exists()) {
                        rt.delete();
                    }
                    rangeTmp = null;
                    final String why = rr != null && rr.reason != null ? rr.reason : "no result";
                    AndroidUtilities.runOnUIThread(() -> statusLine.setText("Range download failed (" + why + ") - downloading the whole video instead..."));
                    org.telegram.messenger.FileLoader fl = org.telegram.messenger.FileLoader.getInstance(account);
                    // A paused viewer stream holds the file name but never completes the full file,
                    // and loadDocumentsSync would then wait on it instead of downloading: cancel it first.
                    if (pendingMessage.getDocument() != null) {
                        String key = org.telegram.messenger.FileLoader.getAttachFileName(pendingMessage.getDocument());
                        if (fl.isLoadingFile(key)) {
                            java.util.ArrayList<String> keys = new java.util.ArrayList<>();
                            keys.add(key);
                            fl.cancelLoadFiles(keys);
                        }
                        fl.loadFile(pendingMessage.getDocument(), pendingMessage, org.telegram.messenger.FileLoader.PRIORITY_NORMAL, 0);
                    }
                    java.util.ArrayList<org.telegram.messenger.MessageObject> one = new java.util.ArrayList<>();
                    one.add(pendingMessage);
                    com.radolyn.ayugram.utils.seq.AyuSequentialUtils.loadDocumentsSync(account, one);
                    File dl = fl.getPathToMessage(pendingMessage.messageOwner);
                    if (dl != null && dl.exists() && !dl.isDirectory()) {
                        srcPath = dl.getAbsolutePath();
                    } else {
                        boolean stillLoading = pendingMessage.getDocument() != null && fl.isLoadingFile(org.telegram.messenger.FileLoader.getAttachFileName(pendingMessage.getDocument()));
                        srcPathFailDetail = stillLoading
                                ? "download still running after several minutes (slow connection) - try again when it finishes"
                                : "Telegram's downloader failed; the video may be gone from the server";
                    }
                }
            }
            if (srcPath == null) {
                final String detail = srcPathFailDetail != null ? " (" + srcPathFailDetail + ")" : "";
                AndroidUtilities.runOnUIThread(() -> onCutDone(out, false, "Could not get the video onto the phone." + detail, -1, -1, s, e));
                return;
            }
            final String cutSrc = srcPath;
            if (ex) {
                startProgressPoll();
            }
            String reason = null;
            long snappedA = -1, snappedB = -1;
            boolean ok;
            if (ex) {
                org.telegram.messenger.video.OversizeCompressor.Result r = org.telegram.messenger.video.OversizeCompressor.compressRangeOriginalQuality(cutSrc, out, s, e);
                ok = r.ok && r.file != null && r.file.length() > 0;
                reason = r.reason;
            } else {
                org.telegram.messenger.video.LosslessVideoSplitter.CutResult r = org.telegram.messenger.video.LosslessVideoSplitter.cut(cutSrc, out, s, e);
                ok = r.ok && r.file != null && r.file.length() > 0;
                reason = r.reason;
                snappedA = r.snappedStartUs;
                snappedB = r.snappedEndUs;
            }
            if (rangeTmp != null) {
                rangeTmp.delete();
            }
            final boolean fOk = ok;
            final String fReason = reason;
            final long fSA = snappedA, fSB = snappedB;
            AndroidUtilities.runOnUIThread(() -> onCutDone(out, fOk, fReason, fSA, fSB, s, e));
          } catch (Throwable t) {
            // v4.39: never let a cut failure kill the app - report it in the panel instead.
            final String crashReason = "cut crashed: " + t;
            AndroidUtilities.runOnUIThread(() -> onCutDone(out, false, crashReason, -1, -1, s, e));
          }
        }, "player-cut").start();
    }

    private void startProgressPoll() {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                if (!cutting) {
                    return;
                }
                int pct = LockedTransferRunner.getProgressPct();
                if (pct >= 0) {
                    statusLine.setText("Cutting (Exact, re-encoding)... " + pct + "%");
                }
                AndroidUtilities.runOnUIThread(this, 500);
            }
        }, 600);
    }

    private void onCutDone(File out, boolean ok, String reason, long snappedA, long snappedB, long s, long e) {
        if (!ok) {
            cutting = false;
            setButtonsEnabled(true);
            if (out.exists()) {
                out.delete();
            }
            statusLine.setText("Cut failed: " + (reason == null ? "unknown" : reason));
            return;
        }
        final String snapNote = (snappedA >= 0 && (snappedA != s || snappedB != e))
                ? " Snapped to keyframes: " + fmtTime(snappedA) + " - " + fmtTime(snappedB) + "."
                : "";
        final String name = outBase + "_cut_" + fmtFileTime(snappedA >= 0 ? snappedA : s) + "-" + fmtFileTime(snappedB >= 0 ? snappedB : e) + ".mp4";
        if (noKeep()) {
            // v4.28: skip the Movies/Roidgram copy. The temp file (external cache since
            // v4.38 - an app-private file is rejected by the send pipeline) is handed to
            // Open/Share/Send to chat via the FileProvider (the send pipeline copies it
            // into its own cache, so the upload does not need this file afterwards) and
            // it is deleted when the panel closes or on the next sweep.
            resultUri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".provider", out);
            tempResultFile = out;
            long bytes = out.length();
            cutting = false;
            setButtonsEnabled(true);
            statusLine.setText("Done: " + name + " (" + (bytes >> 20) + " MB) - temp only, deleted when you close this panel." + snapNote);
            actionRow.setVisibility(GONE);
            resultRow.setVisibility(VISIBLE);
            toast("Cut ready (not saved to the gallery)");
            return;
        }
        statusLine.setText("Saving to Movies/Roidgram...");
        new Thread(() -> {
            Uri uri = saveToMovies(name, out);
            long bytes = out.length();
            out.delete();
            AndroidUtilities.runOnUIThread(() -> {
                cutting = false;
                setButtonsEnabled(true);
                if (uri == null) {
                    statusLine.setText("Cut worked, but saving to Movies failed.");
                    return;
                }
                resultUri = uri;
                statusLine.setText("Done: Movies/Roidgram/" + name + " (" + (bytes >> 20) + " MB)." + snapNote);
                actionRow.setVisibility(GONE);
                resultRow.setVisibility(VISIBLE);
                toast("Saved to Movies/Roidgram/" + name);
            });
        }, "player-cut-save").start();
    }

    private static String fmtFileTime(long us) {
        long s = Math.max(0, us / 1_000_000L);
        return (s / 3600) + "-" + String.format("%02d-%02d", (s / 60) % 60, s % 60);
    }

    private void setButtonsEnabled(boolean on) {
        cutBtn.setEnabled(on);
        cutBtn.setAlpha(on ? 1f : 0.5f);
        cancelBtn.setEnabled(on);
    }

    /** v4.26: hand the cut file to Roidgram's own share flow - its chat picker opens
     *  and the video sends only after the user picks a chat (standard send pipeline;
     *  the app's >2 GB hook still applies for oversized cuts). */
    private void sendToChat() {
        if (resultUri == null) {
            return;
        }
        try {
            Intent i = new Intent(getContext(), LaunchActivity.class);
            i.setAction(Intent.ACTION_SEND);
            i.setType("video/mp4");
            i.putExtra(Intent.EXTRA_STREAM, resultUri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(i);
        } catch (Throwable t) {
            FileLog.e(t);
            toast("Could not open the chat picker.");
        }
    }

    private void openResult(boolean share) {
        if (resultUri == null) {
            return;
        }
        try {
            Intent i = new Intent(share ? Intent.ACTION_SEND : Intent.ACTION_VIEW);
            if (share) {
                i.setType("video/mp4");
                i.putExtra(Intent.EXTRA_STREAM, resultUri);
            } else {
                i.setDataAndType(resultUri, "video/mp4");
            }
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(Intent.createChooser(i, share ? "Share the cut video" : "Open the cut video"));
        } catch (Throwable t) {
            FileLog.e(t);
            toast("No app can handle this: " + t);
        }
    }

    private static Uri saveToMovies(String name, File src) {
        try {
            ContentResolver cr = ApplicationLoader.applicationContext.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            Uri uri;
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                v.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Roidgram");
                uri = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
            } else {
                uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            }
            if (uri == null) {
                return null;
            }
            try (OutputStream os = cr.openOutputStream(uri); FileInputStream in = new FileInputStream(src)) {
                byte[] b = new byte[1024 * 1024];
                int r;
                while ((r = in.read(b)) > 0) {
                    os.write(b, 0, r);
                }
            }
            return uri;
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        }
    }

    private void toast(String s) {
        Toast.makeText(getContext(), s, Toast.LENGTH_LONG).show();
    }
}
