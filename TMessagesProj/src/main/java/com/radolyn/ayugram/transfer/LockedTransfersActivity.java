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
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;

/** Simple list of locked-transfer jobs with Resume / Pause / Retry failed / Resend uncertain / Remove. */
public class LockedTransfersActivity extends BaseFragment implements LockedTransferRunner.Listener, JoinSplitRunner.Listener {
    private LinearLayout list;
    private Context ctx;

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
        scroll.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(24));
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
    }

    @Override
    public void onPause() {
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

    private void rebuild() {
        if (list == null) {
            return;
        }
        list.removeAllViews();
        final android.content.SharedPreferences lp = ctx.getSharedPreferences("locked_transfer", 0);
        final boolean testOn = lp.getLong("test_cap_bytes", 0) > 0;
        final boolean splitOn = lp.getBoolean("split_oversize_lossless", false);
        list.addView(text("Video limit for compression", true, false));
        list.addView(text(testOn ? "TEST MODE: videos of 50 MB or more are compressed to under 50 MB. Use this only with your own small test file." : (splitOn
                ? "Normal: videos at or over 2 GB (also with Premium) are split losslessly into parts under 2 GB (switch below)."
                : "Normal: videos at or over 2 GB (also with Premium) are converted into one MP4 under 2 GB."), false, true));
        list.addView(button(testOn ? "Switch to normal limit" : "Switch to test mode (50 MB)", v -> {
            lp.edit().putLong("test_cap_bytes", testOn ? 0 : 50L * 1024 * 1024).apply();
            rebuild();
        }));
        list.addView(text("Split oversize videos instead of converting", true, false));
        list.addView(text(splitOn
                ? "ON: a video at or over the limit is cut losslessly into parts under the limit (fast, original quality, several files; the parts can be joined again below)."
                : "OFF: a video at or over the limit is converted into one MP4 under the limit (slower, one file).", false, true));
        list.addView(button(splitOn ? "Turn off: convert into one file" : "Turn on: split into parts", v -> {
            lp.edit().putBoolean("split_oversize_lossless", !splitOn).apply();
            rebuild();
        }));
        final boolean delOn = lp.getBoolean("delete_original_after_sent", false);
        list.addView(text("Delete original after transfer", true, false));
        list.addView(text(delOn
                ? "ON: after a video is confirmed fully sent, its local copy on this phone is deleted (source message and chats stay untouched). For converted videos the chat then holds only the compressed copy."
                : "OFF: original videos stay on this phone after the transfer.", false, true));
        list.addView(button(delOn ? "Turn off" : "Turn on: delete originals after success", v -> {
            lp.edit().putBoolean("delete_original_after_sent", !delOn).apply();
            rebuild();
        }));
        list.addView(text("Join split videos", true, false));
        if (JoinSplitRunner.scanning) {
            list.addView(text("Scanning chats for split parts...", false, true));
        } else if (JoinSplitRunner.running) {
            list.addView(text(JoinSplitRunner.status, false, false));
            if (JoinSplitRunner.pct >= 0) {
                android.widget.ProgressBar pb = new android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
                pb.setMax(100);
                pb.setProgress(JoinSplitRunner.pct);
                list.addView(pb, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(8)));
            }
            list.addView(button("Cancel join", v -> JoinSplitRunner.cancel()));
        } else {
            list.addView(text("Combine the parts of a split video back into one MP4 on this phone (lossless, saved to Movies/Roidgram). The parts stay in the chat.", false, true));
            list.addView(button("Find split videos and join", v -> startJoinFlow()));
            if (!JoinSplitRunner.lastResult.isEmpty()) {
                list.addView(text(JoinSplitRunner.lastResult, false, true));
            }
        }
        ArrayList<LockedTransferJob> jobs = LockedTransferStore.all();
        if (jobs.isEmpty()) {
            list.addView(text("No locked transfers yet.", true, false));
            list.addView(text("Forwarding messages from a chat with restricted saving creates a job here. A job survives app restarts and can be resumed without selecting again. Unrestricted chats keep using normal forwarding.", false, true));
            return;
        }
        for (LockedTransferJob j : jobs) {
            list.addView(card(j));
        }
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
        if (running) {
            c.addView(text(LockedTransferRunner.getStatus(), false, true));
            int pct = LockedTransferRunner.getProgressPct();
            String phase = LockedTransferRunner.getProgressPhase();
            if (pct >= 0 && phase != null && !phase.isEmpty()) {
                c.addView(text(phase + "  " + pct + "%", false, false));
                android.widget.ProgressBar pb = new android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
                pb.setMax(100);
                pb.setProgress(pct);
                c.addView(pb, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(8)));
            }
            String det = LockedTransferRunner.getDetail();
            if (det != null && !det.isEmpty()) {
                c.addView(text(det, false, true));
            }
        } else if (j.lastError != null) {
            c.addView(text(j.lastError, false, true));
        }
        int u = j.count(LockedTransferJob.UNCERTAIN);
        if (u > 0) {
            c.addView(text("Uncertain items were being uploaded when the transfer stopped. They may or may not have arrived, so they are held and never resent automatically.", false, true));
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
            if (j.hasPending()) {
                row.addView(button("Resume", v -> {
                    if (LockedTransferRunner.isRunning()) {
                        android.widget.Toast.makeText(ctx, "Another transfer is running. Pause it first; this one starts after it finishes.", android.widget.Toast.LENGTH_LONG).show();
                        return;
                    }
                    LockedTransferRunner.start(j, null);
                }));
            }
            if (j.count(LockedTransferJob.FAILED) > 0) {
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
            if (u > 0) {
                row.addView(button("Resend uncertain", v -> {
                    AlertDialog.Builder b = new AlertDialog.Builder(ctx);
                    b.setTitle("Resend " + u + " uncertain item(s)?");
                    b.setMessage("They may already be in the target chat. Resending can create duplicates there. Check the target chat first if you are unsure.");
                    b.setPositiveButton("Resend anyway", (d, w) -> {
                        j.requeue(LockedTransferJob.UNCERTAIN);
                        LockedTransferStore.changed();
                        rebuild();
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
