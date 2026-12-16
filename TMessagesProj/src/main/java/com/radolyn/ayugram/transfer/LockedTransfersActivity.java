package com.radolyn.ayugram.transfer;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DownloadController;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;

import java.util.ArrayList;

/** Simple list of locked-transfer jobs with Resume / Pause / Retry failed / Resend uncertain / Remove. */
public class LockedTransfersActivity extends BaseFragment implements LockedTransferRunner.Listener, JoinSplitRunner.Listener {
    private LinearLayout list;
    private Context ctx;
    /** v4.30: 2 s ticker that keeps the Downloads section's progress bars live while visible. */
    private boolean dlTicking;
    private final Runnable dlTicker = new Runnable() {
        @Override
        public void run() {
            if (!dlTicking) {
                return;
            }
            rebuild();
            AndroidUtilities.runOnUIThread(this, 2000);
        }
    };

    @Override
    public View createView(Context context) {
        ctx = context;
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Locked transfers");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });
        ScrollView scroll = new ScrollView(context);
        scroll.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, 0, 0, AndroidUtilities.dp(24));
        scroll.addView(list);
        fragmentView = scroll;
        rebuild();
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        LockedTransferRunner.setListener(this);
        JoinSplitRunner.setListener(this);
        rebuild();
        if (!dlTicking) {
            dlTicking = true;
            AndroidUtilities.runOnUIThread(dlTicker, 2000);
        }
    }

    @Override
    public void onPause() {
        dlTicking = false;
        AndroidUtilities.cancelRunOnUIThread(dlTicker);
        super.onPause();
        LockedTransferRunner.setListener(null);
        JoinSplitRunner.setListener(null);
    }

    @Override
    public void onChanged() {
        rebuild();
    }

    private TextView text(String s, boolean bold, boolean gray) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(bold ? 16 : 14);
        t.setTextColor(Theme.getColor(gray ? Theme.key_windowBackgroundWhiteGrayText : Theme.key_windowBackgroundWhiteBlackText));
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        t.setPadding(0, AndroidUtilities.dp(2), 0, AndroidUtilities.dp(2));
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(ctx);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private TextView section(String s) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
        t.setPadding(AndroidUtilities.dp(21), AndroidUtilities.dp(16), AndroidUtilities.dp(21), AndroidUtilities.dp(6));
        return t;
    }

    private LinearLayout whiteBox() {
        LinearLayout b = new LinearLayout(ctx);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        return b;
    }

    private LinearLayout padded() {
        LinearLayout p = new LinearLayout(ctx);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(AndroidUtilities.dp(21), AndroidUtilities.dp(6), AndroidUtilities.dp(21), AndroidUtilities.dp(10));
        return p;
    }

    private void rebuild() {
        if (list == null) {
            return;
        }
        list.removeAllViews();
        final android.content.SharedPreferences lp = ctx.getSharedPreferences("locked_transfer", 0);
        final boolean testOn = lp.getLong("test_cap_bytes", 0) > 0;
        final boolean splitOn = lp.getBoolean("split_oversize_lossless", false);
        final boolean nameCapOn = lp.getBoolean("caption_file_name", false);
        final boolean delOn = lp.getBoolean("delete_original_after_sent", false);
        final long cutStartUs = lp.getLong("cut_start_us", -1);
        final long cutEndUs = lp.getLong("cut_end_us", -1);
        final boolean cutExact = lp.getBoolean("cut_exact", false);

        // v4.59: background reliability depends on the battery-optimization exemption -
        // without it Android (and this ROM especially) can kill the process mid-transfer.
        android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isIgnoringBatteryOptimizations(ctx.getPackageName())) {
            LinearLayout warn = whiteBox();
            LinearLayout wp = padded();
            wp.addView(text("Background transfers can be stopped by the system. Tap to exempt this app from battery optimization so locked transfers keep running.", false, true));
            wp.addView(button("Allow background running", v -> {
                try {
                    android.content.Intent i = new android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:" + ctx.getPackageName()));
                    getParentActivity().startActivity(i);
                } catch (Throwable e) {
                    try {
                        getParentActivity().startActivity(new android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Throwable e2) {
                        org.telegram.messenger.FileLog.e(e2);
                    }
                }
            }));
            warn.addView(wp);
            list.addView(warn);
        }

        // ---- Options ----
        list.addView(section("Options"));
        LinearLayout opts = whiteBox();
        TextCheckCell splitCell = new TextCheckCell(ctx);
        splitCell.setTextAndValueAndCheck("Split into parts", splitOn
                ? "On: over-limit videos are cut losslessly into parts (joinable below)"
                : "Off: over-limit videos are converted into one MP4 under the limit", splitOn, true, true);
        splitCell.setOnClickListener(v -> {
            lp.edit().putBoolean("split_oversize_lossless", !splitOn).apply();
            rebuild();
        });
        opts.addView(splitCell);
        TextCheckCell capCell = new TextCheckCell(ctx);
        capCell.setTextAndValueAndCheck("File name in the caption", nameCapOn
                ? "On: the caption of a converted or cut video starts with its file name"
                : "Off: converted videos keep only your caption", nameCapOn, true, true);
        capCell.setOnClickListener(v -> {
            lp.edit().putBoolean("caption_file_name", !nameCapOn).apply();
            rebuild();
        });
        opts.addView(capCell);
        TextSettingsCell cutCell = new TextSettingsCell(ctx);
        cutCell.setTextAndValue("Custom cut", cutStartUs < 0 ? "Off" : fmtCut(cutStartUs) + " - " + (cutEndUs > 0 ? fmtCut(cutEndUs) : "end") + (cutExact ? ", Exact" : ", Fast") + (lp.getBoolean("cut_range_download", true) ? ", partial download" : ""), true);
        cutCell.setOnClickListener(v -> showCutRangeDialog(lp, cutStartUs, cutEndUs));
        opts.addView(cutCell);
        TextCheckCell delCell = new TextCheckCell(ctx);
        delCell.setTextAndValueAndCheck("Delete original after transfer", delOn
                ? "On: deleted only after the server confirms the send (chats stay untouched)"
                : "Off: originals stay on this phone after the transfer", delOn, true, true);
        delCell.setOnClickListener(v -> {
            lp.edit().putBoolean("delete_original_after_sent", !delOn).apply();
            rebuild();
        });
        opts.addView(delCell);
        TextCheckCell testCell = new TextCheckCell(ctx);
        testCell.setTextAndValueAndCheck("Test mode (50 MB)", testOn
                ? "TEST MODE ACTIVE: videos of 50 MB or more are compressed to under 50 MB"
                : "For your own small test files only", testOn, true, false);
        testCell.setOnClickListener(v -> {
            lp.edit().putLong("test_cap_bytes", testOn ? 0 : 50L * 1024 * 1024).apply();
            rebuild();
        });
        opts.addView(testCell);
        list.addView(opts);

        // ---- Actions ----
        list.addView(section("Actions"));
        LinearLayout acts = whiteBox();
        if (JoinSplitRunner.scanning) {
            LinearLayout p = padded();
            p.addView(text("Scanning chats for split parts...", false, true));
            acts.addView(p);
        } else if (JoinSplitRunner.running) {
            LinearLayout p = padded();
            p.addView(text(JoinSplitRunner.status, false, false));
            if (JoinSplitRunner.pct >= 0) {
                android.widget.ProgressBar pb = new android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
                pb.setMax(100);
                pb.setProgress(JoinSplitRunner.pct);
                p.addView(pb, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(8)));
            }
            p.addView(button("Cancel join", v -> JoinSplitRunner.cancel()));
            acts.addView(p);
        } else {
            TextSettingsCell projCell = new TextSettingsCell(ctx);
            projCell.setTextAndValue("New transfer project", "Pick videos from one chat and send them all to another, locked or not", false);
            projCell.setOnClickListener(v -> startProjectFlow());
            acts.addView(projCell);
            TextSettingsCell compCell = new TextSettingsCell(ctx);
            compCell.setTextAndValue("Compress oversized videos in a chat", "Videos over the upload limit are compressed and re-uploaded into the same chat; originals stay", false);
            compCell.setOnClickListener(v -> {
                final int account = UserConfig.selectedAccount;
                ArrayList<TransferProjectCreator.ChatEntry> chats = TransferProjectCreator.fetchDialogs(account);
                if (chats.isEmpty()) {
                    android.widget.Toast.makeText(ctx, "No chats found yet. Open the chat list once, then try again.", android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                pickChat("Compress oversized videos in which chat?", chats, c -> TransferProjectCreator.startCompressFlow(ctx, account, c.id, 0, c.title));
            });
            acts.addView(compCell);
            TextSettingsCell joinCell = new TextSettingsCell(ctx);
            joinCell.setTextAndValue("Join split videos", "Lossless, saved to Movies/Roidgram; parts stay in the chat", false);
            joinCell.setOnClickListener(v -> startJoinFlow());
            acts.addView(joinCell);
            if (!JoinSplitRunner.lastResult.isEmpty()) {
                LinearLayout p = padded();
                p.addView(text(JoinSplitRunner.lastResult, false, true));
                acts.addView(p);
            }
        }
        list.addView(acts);

        // ---- Projects (v4.27) then classic Transfers ----
        ArrayList<LockedTransferJob> jobs = LockedTransferStore.all();
        ArrayList<LockedTransferJob> projects = new ArrayList<>();
        ArrayList<LockedTransferJob> classic = new ArrayList<>();
        for (LockedTransferJob j : jobs) {
            if (j.project) {
                projects.add(j);
            } else {
                classic.add(j);
            }
        }
        if (!projects.isEmpty()) {
            list.addView(section("Projects"));
            for (LockedTransferJob j : projects) {
                addJobCard(j);
            }
        }
        list.addView(section("Transfers"));
        if (classic.isEmpty()) {
            LinearLayout emp = whiteBox();
            LinearLayout p = padded();
            p.addView(text(projects.isEmpty() ? "No locked transfers yet." : "No classic transfers.", true, false));
            p.addView(text("Forwarding messages from a chat with restricted saving creates a job here. A job survives app restarts and can be resumed without selecting again. Unrestricted chats keep using normal forwarding. Use New transfer project above to pick videos yourself.", false, true));
            emp.addView(p);
            list.addView(emp);
            return;
        }
        for (LockedTransferJob j : classic) {
            addJobCard(j);
        }

        addDownloadsSection();
    }

    /**
     * v4.30: Downloads section - current downloads with live progress plus this session's
     * finished downloads (DownloadController's own lists, same data as the app's Downloads
     * tab). Read-only; nothing here can be deleted from this screen.
     */
    private void addDownloadsSection() {
        final int account = UserConfig.selectedAccount;
        ArrayList<MessageObject> current = new ArrayList<>();
        for (MessageObject m : DownloadController.getInstance(account).downloadingFiles) {
            // v4.59: only show downloads that are actually loading right now - entries left
            // over from a killed process (stale "Downloading now" rows) are filtered out.
            if (org.telegram.messenger.FileLoader.getInstance(account).isLoadingFile(m.getFileName())) {
                current.add(m);
            }
        }
        ArrayList<MessageObject> recent = new ArrayList<>(DownloadController.getInstance(account).recentDownloadingFiles);
        list.addView(section("Manual downloads"));
        LinearLayout box = whiteBox();
        LinearLayout p = padded();
        if (current.isEmpty()) {
            p.addView(text("Nothing is downloading right now.", false, false));
        } else {
            p.addView(text("Downloading now", true, false));
            for (MessageObject m : current) {
                String name = m.getFileName();
                if (name == null || name.isEmpty()) {
                    name = "file";
                }
                long size = m.getSize();
                Float prog = ImageLoader.getInstance().getFileProgress(m.getFileName());
                String line = name + "  (" + (size >> 20) + " MB)";
                p.addView(text(prog != null
                        ? line + "  -  " + Math.min(100, (int) (prog * 100)) + "%" + TransferEta.eta("dl:" + m.getFileName(), prog)
                        : line, false, false));
                if (prog != null) {
                    android.widget.ProgressBar pb = new android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
                    pb.setMax(100);
                    pb.setProgress(Math.min(100, (int) (prog * 100)));
                    p.addView(pb, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(8)));
                }
            }
        }
        if (recent.isEmpty()) {
            p.addView(text("No finished downloads in this session yet.", true, false));
        } else {
            p.addView(text("Finished this session", true, false));
            int shown = 0;
            for (int i = recent.size() - 1; i >= 0 && shown < 20; i--, shown++) {
                MessageObject m = recent.get(i);
                String name = m.getFileName();
                if (name == null || name.isEmpty()) {
                    name = "file";
                }
                p.addView(text(name + "  (" + (m.getSize() >> 20) + " MB)", false, false));
            }
        }
        box.addView(p);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp2.bottomMargin = AndroidUtilities.dp(8);
        list.addView(box, lp2);
    }

    private void addJobCard(LockedTransferJob j) {
        LinearLayout box = whiteBox();
        LinearLayout p = padded();
        p.addView(card(j));
        box.addView(p);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp2.bottomMargin = AndroidUtilities.dp(8);
        list.addView(box, lp2);
    }

    private void showCutRangeDialog(android.content.SharedPreferences lp, long curStartUs, long curEndUs) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(20);
        box.setPadding(pad, AndroidUtilities.dp(8), pad, 0);
        final android.widget.EditText start = new android.widget.EditText(ctx);
        start.setHint("Start (h:mm:ss)");
        if (curStartUs >= 0) start.setText(fmtCut(curStartUs));
        final android.widget.EditText end = new android.widget.EditText(ctx);
        end.setHint("End (h:mm:ss, empty = to the end)");
        if (curEndUs > 0) end.setText(fmtCut(curEndUs));
        box.addView(start);
        box.addView(end);
        final android.widget.Switch exact = new android.widget.Switch(ctx);
        exact.setText("Exact mode (re-encode, frame-accurate; Fast is lossless and snaps to keyframes)");
        exact.setChecked(lp.getBoolean("cut_exact", false));
        box.addView(exact);
        final android.widget.Switch rangeDl = new android.widget.Switch(ctx);
        rangeDl.setText("Download only the cut part (skips downloading the whole video; beta)");
        rangeDl.setChecked(lp.getBoolean("cut_range_download", true));
        box.addView(rangeDl);
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle("Custom cut range");
        b.setView(box);
        b.setNegativeButton("Cancel", null);
        if (curStartUs >= 0) {
            b.setNeutralButton("Clear range", (d, w) -> {
                lp.edit().putLong("cut_start_us", -1).putLong("cut_end_us", -1).putBoolean("cut_range_download", false).apply();
                rebuild();
            });
        }
        b.setPositiveButton("Save", (d, w) -> {
            long s = parseCut(start.getText().toString().trim());
            long e = end.getText().toString().trim().isEmpty() ? -1 : parseCut(end.getText().toString().trim());
            if (s < 0 || (e != -1 && (e <= s))) {
                android.widget.Toast.makeText(ctx, "Enter a start like 0:42:10; the end must be after the start (or empty).", android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            lp.edit().putLong("cut_start_us", s).putLong("cut_end_us", e).putBoolean("cut_exact", exact.isChecked()).putBoolean("cut_range_download", rangeDl.isChecked()).apply();
            rebuild();
        });
        b.show();
    }

    /** Parses h:mm:ss / m:ss / ss into microseconds, -1 when invalid. */
    private static long parseCut(String s) {
        if (s == null || s.isEmpty()) return -1;
        String[] p = s.split(":");
        if (p.length < 1 || p.length > 3) return -1;
        try {
            long sec = 0;
            for (String part : p) {
                if (part.isEmpty() || part.length() > 2 && p.length > 1) return -1;
                sec = sec * 60 + Long.parseLong(part);
            }
            return sec * 1_000_000L;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String fmtCut(long us) {
        long s = Math.max(0, us / 1_000_000L);
        return (s / 3600) + ":" + String.format("%02d:%02d", (s / 60) % 60, s % 60);
    }

    // ---- Transfer project wizard (v4.27) ----

    private interface ChatPicked {
        void picked(TransferProjectCreator.ChatEntry chat);
    }

    private void startProjectFlow() {
        final int account = UserConfig.selectedAccount;
        ArrayList<TransferProjectCreator.ChatEntry> chats = TransferProjectCreator.fetchDialogs(account);
        if (chats.isEmpty()) {
            android.widget.Toast.makeText(ctx, "No chats found yet. Open the chat list once, then try again.", android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        pickChat("New project: transfer FROM which chat?", chats, src -> loadProjectVideos(account, src, chats));
    }

    private void pickChat(String title, ArrayList<TransferProjectCreator.ChatEntry> chats, ChatPicked cb) {
        String[] names = new String[chats.size()];
        for (int i = 0; i < chats.size(); i++) {
            names[i] = chats.get(i).title;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle(title);
        b.setItems(names, (d, which) -> cb.picked(chats.get(which)));
        b.setNegativeButton("Cancel", null);
        showDialog(b.create());
    }

    private void loadProjectVideos(final int account, final TransferProjectCreator.ChatEntry src, final ArrayList<TransferProjectCreator.ChatEntry> chats) {
        final AlertDialog dlg;
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle(src.title);
        b.setMessage("Loading videos... (0)");
        b.setNegativeButton("Cancel", null);
        dlg = b.create();
        showDialog(dlg);
        TransferProjectCreator.fetchVideos(account, src.id, new TransferProjectCreator.VideosCallback() {
            @Override
            public void page(int loadedSoFar) {
                if (dlg.isShowing()) {
                    dlg.setMessage("Loading videos... (" + loadedSoFar + ")");
                }
            }

            @Override
            public void done(ArrayList<MessageObject> videos, String error) {
                if (dlg.isShowing()) {
                    dlg.dismiss();
                }
                if (error != null) {
                    AlertDialog.Builder e = new AlertDialog.Builder(ctx);
                    e.setTitle("Could not load the videos");
                    e.setMessage(error + "\n\nNothing was sent. You can try again; the search is paged, so very large chats just take a moment.");
                    e.setPositiveButton("OK", null);
                    showDialog(e.create());
                    return;
                }
                if (videos == null || videos.isEmpty()) {
                    AlertDialog.Builder e = new AlertDialog.Builder(ctx);
                    e.setTitle(src.title);
                    e.setMessage("No videos found in this chat.");
                    e.setPositiveButton("OK", null);
                    showDialog(e.create());
                    return;
                }
                pickProjectVideos(account, src, videos, chats);
            }
        });
    }

    private void pickProjectVideos(final int account, final TransferProjectCreator.ChatEntry src, final ArrayList<MessageObject> videos, final ArrayList<TransferProjectCreator.ChatEntry> chats) {
        final String[] names = new String[videos.size()];
        final boolean[] checked = new boolean[videos.size()];
        for (int i = 0; i < videos.size(); i++) {
            MessageObject m = videos.get(i);
            String fn = m.getFileName();
            if (fn == null || fn.isEmpty()) {
                fn = "video #" + m.getId();
            }
            names[i] = fn + "  (" + m.getSize() / 1048576 + " MB)";
            checked[i] = true;
        }
        // android.app.AlertDialog: Telegram's own AlertDialog.Builder has no multi-choice API.
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(ctx);
        b.setTitle(src.title + ": " + videos.size() + " videos");
        b.setMultiChoiceItems(names, checked, (d, which, isChecked) -> checked[which] = isChecked);
        b.setNegativeButton("Cancel", null);
        b.setPositiveButton("Next", (d, w) -> {
            final ArrayList<MessageObject> selected = new ArrayList<>();
            for (int i = 0; i < videos.size(); i++) {
                if (checked[i]) {
                    selected.add(videos.get(i));
                }
            }
            if (selected.isEmpty()) {
                android.widget.Toast.makeText(ctx, "No videos selected.", android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            pickChat("Send " + selected.size() + " videos TO which chat?", chats, dst -> confirmProject(account, src, dst, selected));
        });
        b.show();
    }

    private void confirmProject(final int account, final TransferProjectCreator.ChatEntry src, final TransferProjectCreator.ChatEntry dst, final ArrayList<MessageObject> selected) {
        long totalMb = 0;
        for (MessageObject m : selected) {
            totalMb += m.getSize() / 1048576;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle("Start transfer project?");
        b.setMessage(selected.size() + " videos (" + totalMb + " MB)\nFrom: " + src.title + "\nTo: " + dst.title + "\n\nThe project appears under Projects and survives app restarts. Nothing is deleted from the source chat.");
        b.setNegativeButton("Cancel", null);
        b.setPositiveButton("Start", (d, w) -> {
            boolean nameCapOn = ctx.getSharedPreferences("locked_transfer", 0).getBoolean("caption_file_name", false);
            LockedTransferJob j = LockedTransferRunner.enqueue(account, src.id, dst.id, 0, !nameCapOn, true, src.title + " > " + dst.title, selected);
            j.project = true;
            LockedTransferStore.changed();
            rebuild();
            if (!LockedTransferRunner.isRunning()) {
                LockedTransferRunner.start(j, null);
            } else {
                android.widget.Toast.makeText(ctx, "Project saved; it starts after the current transfer.", android.widget.Toast.LENGTH_LONG).show();
            }
        });
        showDialog(b.create());
    }

    private void startJoinFlow() {
        JoinSplitRunner.scanForGroups(groups -> {
            if (groups.isEmpty()) {
                AlertDialog.Builder b = new AlertDialog.Builder(ctx);
                b.setTitle("No split videos found");
                b.setMessage("No split-part videos were found in the recent history of your transfer targets or Saved Messages. Scroll the chat so the parts load, then try again.");
                b.setPositiveButton("OK", null);
                showDialog(b.create());
                return;
            }
            String[] items = new String[groups.size()];
            for (int i = 0; i < groups.size(); i++) {
                JoinSplitRunner.Group g = groups.get(i);
                items[i] = g.chatTitle + ": " + g.label();
            }
            AlertDialog.Builder b = new AlertDialog.Builder(ctx);
            b.setTitle("Join which video?");
            b.setItems(items, (d, which) -> {
                JoinSplitRunner.Group g = groups.get(which);
                if (!JoinSplitRunner.isComplete(g)) {
                    AlertDialog.Builder b2 = new AlertDialog.Builder(ctx);
                    b2.setTitle("Parts missing");
                    b2.setMessage("Only " + g.parts.size() + " of " + g.total + " parts are in the recent history. Scroll the chat so all parts load, then try again.");
                    b2.setPositiveButton("OK", null);
                    showDialog(b2.create());
                    return;
                }
                AlertDialog.Builder b3 = new AlertDialog.Builder(ctx);
                b3.setTitle("Join " + g.total + " parts?");
                b3.setMessage("Downloads any missing parts, joins them in order (lossless) and saves one MP4 to Movies/Roidgram. The parts stay in the chat.");
                b3.setPositiveButton("Join", (d2, w2) -> {
                    JoinSplitRunner.startJoin(g);
                    rebuild();
                });
                b3.setNegativeButton("Cancel", null);
                showDialog(b3.create());
            });
            b.setNegativeButton("Cancel", null);
            showDialog(b.create());
        });
        rebuild();
    }

    private View card(LockedTransferJob j) {
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(0, AndroidUtilities.dp(10), 0, AndroidUtilities.dp(14));
        boolean running = LockedTransferRunner.getCurrent() == j;
        int total = j.ids.size();
        c.addView(text((j.title.isEmpty() ? "Chat " + j.sourceDialogId : j.title) + "  (account " + (j.account + 1) + ")", true, false));
        c.addView(text("Sent " + j.count(LockedTransferJob.SENT) + " of " + total
                + "  |  pending " + j.count(LockedTransferJob.PENDING)
                + "  |  failed " + j.count(LockedTransferJob.FAILED)
                + "  |  uncertain " + j.count(LockedTransferJob.UNCERTAIN)
                + (j.threadId != 0 ? "  |  into a topic" : ""), false, false));
        // v4.55: job-level determinate progress bar for any unfinished job.
        int sentCount = j.count(LockedTransferJob.SENT);
        if (sentCount < total || running) {
            android.widget.ProgressBar jobBar = new android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
            jobBar.setMax(total);
            jobBar.setProgress(sentCount);
            c.addView(jobBar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(8)));
        }
        if (running) {
            c.addView(text(LockedTransferRunner.getStatus(), false, true));
            String label = LockedTransferRunner.getActiveItemLabel();
            if (label != null && !label.isEmpty()) {
                c.addView(text("Current: " + label, false, false));
            }
            // v4.65: which album item is in flight + where the job stands overall.
            String grp = LockedTransferRunner.getActiveItemGroupInfo();
            int doneNow = j.count(LockedTransferJob.SENT) + 1;
            String posLine = (grp != null && !grp.isEmpty() ? grp + "  ·  " : "") + "item " + Math.min(doneNow, total) + " of " + total + "  ·  " + j.count(LockedTransferJob.PENDING) + " left in queue";
            c.addView(text(posLine, false, false));
            int pct = LockedTransferRunner.getProgressPct();
            float frac = LockedTransferRunner.getProgressFraction();
            String phase = LockedTransferRunner.getProgressPhase();
            if (phase != null && !phase.isEmpty()) {
                // v4.76: ETA/stall sampling sees the real fraction, and 99.x% shows movement.
                String eta = frac >= 0f ? TransferEta.eta("job:" + j.id + ":" + phase, frac)
                        : (pct >= 0 ? TransferEta.eta("job:" + j.id + ":" + phase, pct / 100f) : "");
                String pctText = frac >= 0f ? TransferEta.percentText(frac) : (pct >= 0 ? String.valueOf(pct) : "");
                c.addView(text(phase + (pctText.isEmpty() ? "" : "  " + pctText + "%") + eta, false, false));
                android.widget.ProgressBar pb = new android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
                if (pct >= 0) {
                    pb.setMax(100);
                    pb.setProgress(pct);
                } else {
                    pb.setIndeterminate(true);
                }
                c.addView(pb, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(8)));
            }
            String det = LockedTransferRunner.getDetail();
            if (det != null && !det.isEmpty()) {
                c.addView(text(det, false, true));
            }
        } else if (j.deliveryHold || j.lastError != null) {
            c.addView(text(j.deliveryHold ? LockedTransferJob.DELIVERY_UNCONFIRMED : j.lastError, false, true));
        }
        // v4.66: known Telegram rate limit on this account - how long, and that the
        // transfer continues automatically afterwards (order kept, nothing resent).
        String floodLine = FloodWaitTracker.describe(j.account);
        if (!j.deliveryHold && !floodLine.isEmpty() && j.hasPending()) {
            c.addView(text(floodLine, false, true));
        }
        // v4.62: per-item delivery verification - each confirmed file with its target-chat
        // message id and ack time. The count must match real arrivals; this is the proof.
        String diagnostic = LockedTransferRunner.albumDiagnostic(j);
        if (diagnostic != null) {
            c.addView(text(diagnostic, false, false));
        }
        int verifiedCount = j.verifiedDeliveryCount();
        if (verifiedCount > 0) {
            c.addView(text("Verified delivered: " + verifiedCount, true, false));
            int shown = 0;
            for (java.util.Map.Entry<Integer, String> e : j.sentReceipts.entrySet()) {
                if (!j.isVerifiedReceipt(e.getKey()) || ++shown <= Math.max(0, verifiedCount - 5)) {
                    continue; // show the last 5
                }
                String lbl = j.labels.get(e.getKey());
                c.addView(text("  " + (lbl != null ? lbl : "#" + e.getKey()) + "  →  " + e.getValue(), false, false));
            }
        }
        int u = j.count(LockedTransferJob.UNCERTAIN);
        if (u > 0) {
            c.addView(text("Uncertain items have no verified delivery. They may or may not have arrived and are never resent automatically.", false, true));
        }
        // v4.67: honest labels for source-missing items + duplicate-check state.
        if (j.missingMarked > 0) {
            c.addView(text("Missing in source: " + j.missingMarked + " - Telegram reported them as gone from the source chat (deleted, auto-delete or expired view-once).", false, false));
        }
        if (j.verifyHold) {
            c.addView(text("Duplicate check held an item: it cannot be verified automatically (photo or text) and was NOT resent. Check the target chat manually.", false, true));
        }
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.START);
        if (running) {
            row.addView(button("Pause", v -> LockedTransferRunner.pause()));
            row.addView(button("Cancel", v -> {
                AlertDialog.Builder b = new AlertDialog.Builder(ctx);
                b.setTitle("Cancel this transfer?");
                b.setMessage("The transfer stops and the job is removed from this list. Parts already sent stay in the target chat; nothing is deleted from any chat.");
                b.setPositiveButton("Cancel transfer", (d, w) -> LockedTransferRunner.cancel());
                b.setNegativeButton("Keep running", null);
                showDialog(b.create());
            }));
        } else {
            if (j.accountOwnerId == 0 && j.isUnfinished()) {
                row.addView(button("Confirm original account", v -> {
                    final long owner = LockedTransferRunner.activeOwner(j);
                    if (owner <= 0) {
                        android.widget.Toast.makeText(ctx, "Sign in to the original account first.", android.widget.Toast.LENGTH_LONG).show();
                        return;
                    }
                    org.telegram.tgnet.TLRPC.User user = UserConfig.getInstance(j.account).getCurrentUser();
                    if (user == null || user.id != owner) return;
                    AlertDialog.Builder b = new AlertDialog.Builder(ctx);
                    b.setTitle("Confirm the original account");
                    b.setMessage("This older job did not save the account identity. Confirm only if "
                            + org.telegram.messenger.UserObject.getUserName(user) + " (account " + (j.account + 1)
                            + ", Telegram ID " + owner + ") is the original account. This will not send or retry anything.");
                    b.setPositiveButton("Confirm account", (d, w) -> {
                        if (LockedTransferRunner.activeOwner(j) != owner || j.accountOwnerId != 0) return;
                        j.accountOwnerId = owner;
                        j.lastError = "Account confirmed. Leave paused until you are ready to Resume.";
                        LockedTransferStore.changed();
                        rebuild();
                    });
                    b.setNegativeButton("Cancel", null);
                    showDialog(b.create());
                }));
            }
            if (!j.deliveryHold && j.hasPending() && j.accountOwnerId != 0) {
                // v4.65: every card continues on its own - tap queues it behind the running one.
                row.addView(button("Resume", v -> LockedTransferRunner.start(j, null)));
            }
            if (!j.deliveryHold && LockedTransferRunner.ownerMatches(j) && j.count(LockedTransferJob.FAILED) > 0) {
                row.addView(button("Retry failed", v -> {
                    j.requeue(LockedTransferJob.FAILED);
                    j.lastError = null;
                    LockedTransferStore.changed();
                    rebuild();
                    if (!LockedTransferRunner.isRunning()) {
                        LockedTransferRunner.start(j, null);
                    }
                }));
            }
            if (LockedTransferRunner.ownerMatches(j) && u > 0) {
                row.addView(button(j.deliveryHold ? "Verify & resume" : "Resend uncertain", v -> {
                    AlertDialog.Builder b = new AlertDialog.Builder(ctx);
                    b.setTitle(j.deliveryHold ? "Verify uncertain delivery?" : "Resend " + u + " uncertain item(s)?");
                    b.setMessage("Duplicate protection: the target chat is checked for copies first. What is already there is adopted as sent (never resent); only what is really missing is sent. Items that cannot be verified automatically (photos, text) stay held.");
                    b.setPositiveButton(j.deliveryHold ? "Check and resume" : "Check, then resend", (d, w) -> {
                        int requeued = j.requeueForVerify();
                        if (requeued == 0) {
                            android.widget.Toast.makeText(ctx, "No uncertain items are available to verify.", android.widget.Toast.LENGTH_LONG).show();
                            rebuild();
                            return;
                        }
                        j.verifyHold = false;
                        j.lastError = null;
                        LockedTransferStore.changed();
                        rebuild();
                        // Continue right away, in order: the requeued item is the first pending.
                        if (!LockedTransferRunner.isRunning()) {
                            LockedTransferRunner.start(j, null);
                        }
                    });
                    b.setNegativeButton("Cancel", null);
                    showDialog(b.create());
                }));
            }
            // v4.67: mass-missing decision - only shown while the guard holds the job.
            if (!j.deliveryHold && LockedTransferRunner.ownerMatches(j) && j.missingGuardHold) {
                row.addView(button("Skip missing", v -> {
                    AlertDialog.Builder b = new AlertDialog.Builder(ctx);
                    b.setTitle("Skip " + j.missingIds.size() + " missing item(s)?");
                    b.setMessage("They are marked as missing in the source chat and the job continues without them. Nothing is sent twice and nothing is deleted anywhere.");
                    b.setPositiveButton("Skip them", (d, w) -> {
                        for (int id : j.missingIds) {
                            j.markMissing(id);
                            j.missingMarked++;
                        }
                        j.missingIds.clear();
                        j.missingGuardHold = false;
                        j.lastError = null;
                        LockedTransferStore.changed();
                        rebuild();
                        if (!LockedTransferRunner.isRunning()) {
                            LockedTransferRunner.start(j, null);
                        }
                    });
                    b.setNegativeButton("Cancel", null);
                    showDialog(b.create());
                }));
            }
            row.addView(button("Remove", v -> {
                AlertDialog.Builder b = new AlertDialog.Builder(ctx);
                b.setTitle("Remove this job?");
                b.setMessage("Only the job record is removed. Nothing is deleted from either chat, and files on your device are not touched.");
                b.setPositiveButton("Remove", (d, w) -> {
                    LockedTransferStore.remove(j);
                    rebuild();
                });
                b.setNegativeButton("Cancel", null);
                showDialog(b.create());
            }));
        }
        c.addView(row);
        return c;
    }
}
