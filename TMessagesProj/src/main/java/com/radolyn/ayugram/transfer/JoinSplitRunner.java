package com.radolyn.ayugram.transfer;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.provider.MediaStore;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Joins split video parts (uploaded by a locked transfer) back into one MP4 on the phone.
 * Scans recent chat history for "_partIofN.mp4" documents, downloads missing parts,
 * concatenates losslessly (LosslessVideoJoiner) and saves the result to Movies/Roidgram.
 * Chat content is only read and downloaded; nothing in any chat is changed.
 */
public class JoinSplitRunner {

    public interface Listener {
        void onChanged();
    }

    private static volatile Listener listener;
    public static void setListener(Listener l) { listener = l; }

    private static void changed() {
        Listener l = listener;
        if (l != null) AndroidUtilities.runOnUIThread(l::onChanged);
    }

    public static class Group {
        public int account;
        public long dialogId;
        public String chatTitle = "";
        public String base = "";
        public int total;
        public long totalBytes;
        public final HashMap<Integer, MessageObject> parts = new HashMap<>();
        public String label() {
            return base + " - " + parts.size() + "/" + total + " parts in recent history"
                    + (totalBytes > 0 ? " - about " + (totalBytes >> 20) + " MB" : "");
        }
    }

    private static final Pattern PART_NAME = Pattern.compile("^(.+)_part(\\d+)of(\\d+)\\.mp4$", Pattern.CASE_INSENSITIVE);

    public static volatile boolean scanning;
    public static volatile boolean running;
    public static volatile boolean cancelRequested;
    public static volatile String status = "";
    public static volatile int pct = -1;
    public static volatile String lastResult = "";

    public static void cancel() {
        cancelRequested = true;
        changed();
    }

    /** Chats worth scanning: every job target plus Saved Messages of each logged-in account. */
    public static void scanForGroups(Utilities.Callback<ArrayList<Group>> done) {
        if (scanning) return;
        scanning = true;
        changed();
        ArrayList<long[]> targets = new ArrayList<>(); // [account, dialogId]
        for (LockedTransferJob j : LockedTransferStore.all()) {
            boolean have = false;
            for (long[] t : targets) if (t[0] == j.account && t[1] == j.targetDialogId) { have = true; break; }
            if (!have) targets.add(new long[]{j.account, j.targetDialogId});
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) continue;
            long self = UserConfig.getInstance(a).getClientUserId();
            boolean have = false;
            for (long[] t : targets) if (t[0] == a && t[1] == self) { have = true; break; }
            if (!have) targets.add(new long[]{a, self});
        }
        ArrayList<Group> groups = new ArrayList<>();
        final int[] left = {targets.size()};
        if (left[0] == 0) {
            scanning = false;
            changed();
            AndroidUtilities.runOnUIThread(() -> done.run(groups));
            return;
        }
        for (long[] t : targets) {
            scanChat((int) t[0], t[1], groups, () -> {
                if (--left[0] == 0) {
                    scanning = false;
                    changed();
                    AndroidUtilities.runOnUIThread(() -> done.run(groups));
                }
            });
        }
    }

    private static void scanChat(int account, long dialogId, ArrayList<Group> groups, Runnable then) {
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        req.limit = 200;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (error == null && response instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                MessagesController.getInstance(account).putUsers(res.users, false);
                MessagesController.getInstance(account).putChats(res.chats, false);
                HashMap<String, Group> byBase = new HashMap<>();
                for (TLRPC.Message m : res.messages) {
                    if (m == null || m instanceof TLRPC.TL_messageEmpty) continue;
                    m.dialog_id = dialogId;
                    MessageObject mo = new MessageObject(account, m, false, false);
                    TLRPC.Document doc = mo.getDocument();
                    if (doc == null) continue;
                    String name = FileLoader.getDocumentFileName(doc);
                    if (name == null) continue;
                    Matcher mt = PART_NAME.matcher(name);
                    if (!mt.matches()) continue;
                    String base = mt.group(1);
                    int idx, tot;
                    try {
                        idx = Integer.parseInt(mt.group(2));
                        tot = Integer.parseInt(mt.group(3));
                    } catch (NumberFormatException nfe) { continue; }
                    Group g = byBase.get(base);
                    if (g == null) {
                        g = new Group();
                        g.account = account;
                        g.dialogId = dialogId;
                        g.base = base;
                        g.total = tot;
                        g.chatTitle = titleFor(account, dialogId);
                        byBase.put(base, g);
                    }
                    if (!g.parts.containsKey(idx)) {
                        g.parts.put(idx, mo);
                        g.totalBytes += mo.getSize();
                    }
                }
                for (Group g : byBase.values()) {
                    if (g.parts.size() >= 2) groups.add(g);
                }
            }
            then.run();
        }));
    }

    private static String titleFor(int account, long dialogId) {
        if (dialogId > 0) {
            TLRPC.User u = MessagesController.getInstance(account).getUser(dialogId);
            if (u != null) {
                if (u.self) return "Saved Messages";
                return (u.first_name == null ? "" : u.first_name) + (u.last_name == null ? "" : " " + u.last_name);
            }
        } else {
            TLRPC.Chat c = MessagesController.getInstance(account).getChat(-dialogId);
            if (c != null && c.title != null) return c.title;
        }
        return "Chat " + dialogId;
    }

    public static boolean isComplete(Group g) {
        return g.parts.size() == g.total;
    }

    /** Downloads missing parts, joins, saves to Movies/Roidgram. Runs on a background thread. */
    public static void startJoin(Group g) {
        if (running) return;
        running = true;
        cancelRequested = false;
        pct = 0;
        lastResult = "";
        status = "Preparing the join...";
        changed();
        new Thread(() -> {
            ArrayList<File> files = new ArrayList<>();
            try {
                ArrayList<MessageObject> ordered = new ArrayList<>();
                for (int i = 1; i <= g.total; i++) {
                    MessageObject mo = g.parts.get(i);
                    if (mo == null) {
                        finishJoin("Part " + i + "/" + g.total + " is not in the recent chat history. Scroll the chat so the parts load, then try again.");
                        return;
                    }
                    ordered.add(mo);
                }
                int i = 0;
                for (MessageObject mo : ordered) {
                    i++;
                    if (cancelRequested) { finishJoin("Canceled."); return; }
                    File f = FileLoader.getInstance(g.account).getPathToMessage(mo.messageOwner);
                    if (f == null || !f.exists() || f.length() == 0) {
                        status = "Downloading part " + i + "/" + g.total + "...";
                        pct = (i - 1) * 100 / g.total;
                        changed();
                        FileLoader.getInstance(g.account).loadFile(mo.getDocument(), mo, 1, 0);
                        long waited = 0;
                        while (true) {
                            if (cancelRequested) { finishJoin("Canceled."); return; }
                            File chk = FileLoader.getInstance(g.account).getPathToMessage(mo.messageOwner);
                            if (chk != null && chk.exists() && chk.length() > 0 && chk.length() == mo.getSize()) { f = chk; break; }
                            if (waited > 10 * 60 * 1000) { finishJoin("Part " + i + " could not be downloaded (timeout)."); return; }
                            try { Thread.sleep(500); } catch (InterruptedException ie) { return; }
                            waited += 500;
                        }
                    }
                    files.add(f);
                }
                if (cancelRequested) { finishJoin("Canceled."); return; }
                String outName = g.base + ".mp4";
                File tmp = new File(ApplicationLoader.applicationContext.getCacheDir(), "join_" + System.currentTimeMillis() + ".mp4");
                final int[] lastPct = {-1};
                org.telegram.messenger.video.LosslessVideoJoiner.JoinResult jr =
                        org.telegram.messenger.video.LosslessVideoJoiner.join(files, tmp, (index, total) -> {
                            status = "Joining: part " + index + "/" + total;
                            int p = index * 100 / total;
                            if (p != lastPct[0]) { lastPct[0] = p; pct = p; }
                            changed();
                        });
                if (!jr.ok) {
                    tmp.delete();
                    finishJoin("Join failed: " + jr.reason);
                    return;
                }
                status = "Saving to Movies/Roidgram...";
                changed();
                Uri uri = saveToMovies(g.account, outName, tmp);
                tmp.delete();
                if (uri == null) {
                    finishJoin("Join worked, but saving to Movies failed.");
                    return;
                }
                finishJoin("Done: Movies/Roidgram/" + outName + " (" + (jr.outBytes >> 20) + " MB). The parts stay in the chat.");
            } catch (Throwable t) {
                FileLog.e(t);
                finishJoin("Join failed: " + t);
            }
        }, "join-split").start();
    }

    private static Uri saveToMovies(int account, String name, File src) {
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
            if (uri == null) return null;
            try (OutputStream os = cr.openOutputStream(uri); FileInputStream in = new FileInputStream(src)) {
                byte[] b = new byte[1024 * 1024];
                int r;
                while ((r = in.read(b)) > 0) os.write(b, 0, r);
            }
            return uri;
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        }
    }

    private static void finishJoin(String result) {
        lastResult = result;
        status = "";
        pct = -1;
        running = false;
        changed();
        AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(ApplicationLoader.applicationContext, result, android.widget.Toast.LENGTH_LONG).show());
    }
}
