package com.radolyn.ayugram.transfer;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * v4.27: helpers for the transfer-project wizard in LockedTransfersActivity.
 * fetchDialogs lists chats for the pickers, fetchVideos pages through a chat's
 * videos (messages.search, video filter) so the user can pick which ones go
 * into the project. No caching here: the transfer runner re-fetches each
 * message by id from the server when the job starts.
 */
public class TransferProjectCreator {

    public static class ChatEntry {
        public long id;
        public String title;
    }

    public interface ChatsCallback {
        void done(ArrayList<ChatEntry> chats, String error);
    }

    public interface VideosCallback {
        void page(int loadedSoFar);
        void done(ArrayList<MessageObject> videos, String error);
    }

    /** All visible dialogs with a resolvable title. Must be called on the UI thread. */
    public static ArrayList<ChatEntry> fetchDialogs(int account) {
        MessagesController mc = MessagesController.getInstance(account);
        long self = UserConfig.getInstance(account).getClientUserId();
        ArrayList<ChatEntry> out = new ArrayList<>();
        for (TLRPC.Dialog d : mc.getAllDialogs()) {
            if (d.id == 0 || d.folder_id != 0) {
                continue;
            }
            ChatEntry e = new ChatEntry();
            e.id = d.id;
            if (d.id == self) {
                e.title = "Saved Messages";
            } else if (d.id > 0) {
                TLRPC.User u = mc.getUser(d.id);
                e.title = u != null ? ContactsController.formatName(u) : null;
            } else {
                TLRPC.Chat c = mc.getChat(-d.id);
                e.title = c != null ? c.title : null;
            }
            if (e.title == null || e.title.isEmpty()) {
                continue;
            }
            out.add(e);
        }
        return out;
    }

    /**
     * Pages through every video in a chat, oldest first in the result.
     * Progress goes to VideosCallback.page, the full list (or an error) to done.
     */
    public static void fetchVideos(int account, long dialogId, VideosCallback cb) {
        fetchVideos(account, dialogId, 0, cb);
    }

    /** v4.29: same as fetchVideos, but limited to one forum topic (topMsgId 0 = whole chat). */
    public static void fetchVideos(int account, long dialogId, long topMsgId, VideosCallback cb) {
        fetchVideosPage(account, dialogId, topMsgId, 0, new ArrayList<>(), cb);
    }

    private static void fetchVideosPage(int account, long dialogId, long topMsgId, int offsetId, ArrayList<MessageObject> acc, VideosCallback cb) {
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        req.q = "";
        req.filter = new TLRPC.TL_inputMessagesFilterVideo();
        if (topMsgId != 0) {
            req.top_msg_id = (int) topMsgId;
            req.flags |= 2;
        }
        req.limit = 100;
        req.offset_id = offsetId;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (error != null) {
                if (error.text != null && error.text.startsWith("FLOOD_WAIT_")) {
                    int wait = Math.max(1, Utilities.parseInt(error.text.substring("FLOOD_WAIT_".length())));
                    AndroidUtilities.runOnUIThread(() -> fetchVideosPage(account, dialogId, topMsgId, offsetId, acc, cb), (wait + 1) * 1000L);
                    return;
                }
                cb.done(null, error.text);
                return;
            }
            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
            MessagesController.getInstance(account).putUsers(res.users, false);
            MessagesController.getInstance(account).putChats(res.chats, false);
            int lastId = 0;
            for (TLRPC.Message m : res.messages) {
                if (m == null || m instanceof TLRPC.TL_messageEmpty) {
                    continue;
                }
                m.dialog_id = dialogId;
                MessageObject mo = new MessageObject(account, m, false, false);
                if (mo.getDocument() == null) {
                    continue;
                }
                acc.add(mo);
                if (lastId == 0 || m.id < lastId) {
                    lastId = m.id;
                }
            }
            cb.page(acc.size());
            boolean more = !res.messages.isEmpty() && lastId != 0 && acc.size() < res.count && res.messages.size() >= req.limit;
            if (more) {
                fetchVideosPage(account, dialogId, topMsgId, lastId, acc, cb);
            } else {
                // Search returns newest first; the transfer should send oldest first.
                ArrayList<MessageObject> out = new ArrayList<>();
                for (int i = acc.size() - 1; i >= 0; i--) {
                    out.add(acc.get(i));
                }
                cb.done(out, null);
            }
        }));
    }

    /**
     * v4.29: "compress oversized videos of this chat/topic" flow, shared by the chat
     * menu entry and the Locked transfers screen. Lists the videos, keeps only the ones
     * over the upload limit, confirms, then enqueues a project from the chat into ITSELF
     * (same topic). The existing transfer pipeline compresses (or splits, per the user's
     * Locked transfers settings) and re-uploads each video as a new upload; originals in
     * the chat are never touched, smaller videos are skipped.
     */
    public static void startCompressFlow(final android.content.Context ctx, final int account, final long dialogId, final long threadId, final String chatTitle) {
        final android.app.AlertDialog dlg;
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(ctx);
        b.setTitle(chatTitle);
        b.setMessage("Loading videos... (0)");
        b.setNegativeButton("Cancel", null);
        dlg = b.create();
        dlg.show();
        fetchVideos(account, dialogId, threadId, new VideosCallback() {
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
                    android.app.AlertDialog.Builder e = new android.app.AlertDialog.Builder(ctx);
                    e.setTitle("Could not load the videos");
                    e.setMessage(error + "\n\nNothing was sent.");
                    e.setPositiveButton("OK", null);
                    e.show();
                    return;
                }
                long limit = com.radolyn.ayugram.AyuForward.uploadLimitFor(account);
                final ArrayList<MessageObject> oversized = new ArrayList<>();
                long totalBytes = 0;
                if (videos != null) {
                    for (MessageObject m : videos) {
                        if (m.getSize() >= limit) {
                            oversized.add(m);
                            totalBytes += m.getSize();
                        }
                    }
                }
                if (oversized.isEmpty()) {
                    android.app.AlertDialog.Builder e = new android.app.AlertDialog.Builder(ctx);
                    e.setTitle(chatTitle);
                    e.setMessage("No videos over the upload limit (" + (limit >> 30) + " GB) here. Smaller videos are skipped.");
                    e.setPositiveButton("OK", null);
                    e.show();
                    return;
                }
                android.app.AlertDialog.Builder c = new android.app.AlertDialog.Builder(ctx);
                c.setTitle("Compress " + oversized.size() + " oversized videos?");
                c.setMessage("From: " + chatTitle + (threadId != 0 ? " (this topic)" : "") + "\nTotal: " + (totalBytes >> 30) + " GB\n\nEach is compressed (or split, per your Locked transfers settings) and re-uploaded here as a new upload. Originals stay untouched. Smaller videos are skipped. The job appears under Projects and survives app restarts.");
                c.setNegativeButton("Cancel", null);
                c.setPositiveButton("Start", (d, w) -> {
                    boolean nameCapOn = ctx.getSharedPreferences("locked_transfer", 0).getBoolean("caption_file_name", false);
                    LockedTransferJob j = LockedTransferRunner.enqueue(account, dialogId, dialogId, (int) threadId, !nameCapOn, true, "Compress: " + chatTitle, oversized);
                    j.project = true;
                    LockedTransferStore.changed();
                    if (!LockedTransferRunner.isRunning()) {
                        LockedTransferRunner.start(j, null);
                    } else {
                        android.widget.Toast.makeText(ctx, "Project saved; it starts after the current transfer.", android.widget.Toast.LENGTH_LONG).show();
                    }
                });
                c.show();
            }
        });
    }
}
