package com.radolyn.ayugram.utils.seq;

import android.text.TextUtils;

import com.radolyn.ayugram.controllers.AyuAttachments;
import com.radolyn.ayugram.utils.AyuMessageUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.util.ArrayList;

public abstract class AyuSequentialUtils {

    @FunctionalInterface
    public interface DispatchAction {
        void dispatch();
    }

    private AyuSequentialUtils() {
    }

    public static boolean loadDocumentsSync(int currentAccount, ArrayList<MessageObject> messages) {
        return loadDocumentsSync(currentAccount, messages, null);
    }

    /**
     * v4.63: abort-aware overload. When abort flips true (Pause/Cancel/stop), pending
     * downloads are cancelled and the wait ends immediately - Pause must not sit on
     * "Pausing after the current item..." while a stalled download trickles forever.
     */
    public static boolean loadDocumentsSync(int currentAccount, ArrayList<MessageObject> messages, java.util.function.BooleanSupplier abort) {
        if (messages == null || messages.isEmpty()) {
            return true;
        }

        FileLoader fileLoader = FileLoader.getInstance(currentAccount);
        DummyFileDownloadWaiter waiter = new DummyFileDownloadWaiter(currentAccount);
        ArrayList<Runnable> loadActions = new ArrayList<>();

        for (int i = 0; i < messages.size(); i++) {
            MessageObject messageObject = messages.get(i);
            if (!AyuMessageUtils.isMediaDownloadable(messageObject, false) || hasLocalCopy(currentAccount, messageObject)) {
                continue;
            }

            String trackingKey = getDownloadTrackingKey(messageObject);
            if (TextUtils.isEmpty(trackingKey)) {
                continue;
            }

            waiter.trackPendingDownload(trackingKey);
            if (fileLoader.isLoadingFile(trackingKey)) {
                continue;
            }

            Runnable loadAction = createLoadAction(currentAccount, messageObject);
            if (loadAction != null) {
                loadActions.add(loadAction);
            } else {
                waiter.clearPendingDownload(trackingKey);
            }
        }

        if (!waiter.hasPendingDownloads()) {
            return true;
        }

        waiter.subscribe();
        if (abort != null) {
            Thread watchdog = new Thread(() -> {
                while (!waiter.isReleased()) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (abort.getAsBoolean()) {
                        waiter.cancelPendingDownloads();
                        return;
                    }
                }
            }, "AyuDlAbort");
            watchdog.setDaemon(true);
            watchdog.start();
        }
        for (int i = 0; i < loadActions.size(); i++) {
            AndroidUtilities.runOnUIThread(loadActions.get(i));
        }
        waiter.await();

        return allLocalCopiesReady(currentAccount, messages);
    }

    /** dispatchSendSync outcome: server-confirmed, timed out (may still land), or failed. */
    public static final int SEND_CONFIRMED = 1, SEND_UNCERTAIN = 0, SEND_FAILED = -1;

    /**
     * Returns SEND_CONFIRMED only on a real server-side confirmation, SEND_FAILED on an
     * explicit upload/send failure, and SEND_UNCERTAIN when the wait timed out - a slow
     * upload may still complete in the background, so the caller must not claim success
     * (and must not delete the source) in that state.
     */
    /** v4.62: per-send delivery receipt - what we confirmed, when, and its server id. */
    public static final class SendReceipt {
        public int localId;
        public int serverId;
        public long confirmedAt;
        public boolean uploadWaitExpired;
        public boolean deliveryWaitExpired;
        private TLRPC.Message serverMessage;

        public boolean matchesDestination(int account, long expectedOwner, int peerKind, long peer, int thread) {
            TLRPC.Message message = serverMessage;
            if (message == null || message instanceof TLRPC.TL_messageEmpty || !message.out || message.peer_id == null) return false;
            TLRPC.Peer actual = message.peer_id;
            int actualKind = actual instanceof TLRPC.TL_peerUser ? com.radolyn.ayugram.transfer.TransferPeerBinding.USER
                    : actual instanceof TLRPC.TL_peerChat ? com.radolyn.ayugram.transfer.TransferPeerBinding.GROUP
                    : actual instanceof TLRPC.TL_peerChannel ? com.radolyn.ayugram.transfer.TransferPeerBinding.CHANNEL : 0;
            boolean forum = org.telegram.messenger.ChatObject.isForum(account, peer);
            long actualTopic = forum ? MessageObject.getTopicId(account, message, true) : 0;
            return actualTopic == (forum && thread == 0 ? 1 : thread)
                    && com.radolyn.ayugram.transfer.TransferPeerBinding.ownerMatches(expectedOwner,
                            org.telegram.messenger.UserConfig.getInstance(account).getClientUserId())
                    && com.radolyn.ayugram.transfer.TransferPeerBinding.matches(peerKind, peer, actualKind,
                            DialogObject.getPeerDialogId(actual))
                    && serverId > 0 && serverId == message.id;
        }
    }

    public static int dispatchSendSync(int currentAccount, long targetDialogId, String uploadPath, boolean waitForMessage, boolean waitForUpload, DispatchAction action) {
        return dispatchSendSync(currentAccount, targetDialogId, uploadPath, waitForMessage, waitForUpload, action, null);
    }

    public static int dispatchSendSync(int currentAccount, long targetDialogId, String uploadPath, boolean waitForMessage, boolean waitForUpload, DispatchAction action, SendReceipt receipt) {
        return dispatchSendSync(currentAccount, targetDialogId, uploadPath, waitForMessage, waitForUpload, action, receipt, null);
    }

    /**
     * v4.65: abort-aware overload. When abort flips (Pause/Cancel/stop), the in-flight file
     * upload is cancelled and both waiters release immediately. An aborted send reports
     * SEND_UNCERTAIN - never CONFIRMED (the message may still land from the outbox) and
     * never FAILED (nothing was proven lost).
     */
    /** v4.77: one in-flight send's bound waiters, so an album group can stage every part
     *  first and await each part's own outcome afterwards, in order. */
    public static final class PendingSend {
        public DummyMessageWaiter messageWaiter;
        public DummyFileUploadWaiter uploadWaiter;
        public SendReceipt receipt;
        public java.util.concurrent.atomic.AtomicBoolean aborted;
    }

    public static PendingSend dispatchSendStart(int currentAccount, long targetDialogId, String uploadPath, boolean waitForMessage, boolean waitForUpload, DispatchAction action, SendReceipt receipt, java.util.function.BooleanSupplier abort) {
        PendingSend pending = new PendingSend();
        pending.receipt = receipt;
        pending.aborted = new java.util.concurrent.atomic.AtomicBoolean(false);
        pending.messageWaiter = waitForMessage ? new DummyMessageWaiter(currentAccount) : null;
        pending.uploadWaiter = waitForUpload && !TextUtils.isEmpty(uploadPath) ? new DummyFileUploadWaiter(currentAccount, uploadPath) : null;
        long dialogId = 0L;
        ArrayList<Integer> existingSendingIds = null;

        if (pending.messageWaiter != null) {
            dialogId = resolveDialogId(currentAccount, targetDialogId);
            existingSendingIds = SendMessagesHelper.getInstance(currentAccount).getSendingMessageIds(dialogId);
            pending.messageWaiter.subscribe();
        }
        if (pending.uploadWaiter != null) {
            pending.uploadWaiter.subscribe();
        }

        AndroidUtilities.runOnUIThread(action::dispatch);

        if (abort != null) {
            final DummyMessageWaiter mw = pending.messageWaiter;
            final DummyFileUploadWaiter uw = pending.uploadWaiter;
            final java.util.concurrent.atomic.AtomicBoolean aborted = pending.aborted;
            Thread watchdog = new Thread(() -> {
                while (true) {
                    boolean upDone = uw == null || uw.isReleased();
                    boolean msgDone = mw == null || mw.isReleased();
                    if (upDone && msgDone) {
                        return;
                    }
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (abort.getAsBoolean()) {
                        aborted.set(true);
                        if (!TextUtils.isEmpty(uploadPath)) {
                            try {
                                org.telegram.messenger.FileLoader.getInstance(currentAccount).cancelFileUpload(uploadPath, false);
                            } catch (Throwable ignore) {
                            }
                        }
                        if (uw != null) {
                            uw.abortNow();
                        }
                        if (mw != null) {
                            mw.abortNow();
                        }
                        return;
                    }
                }
            }, "AyuSendAbort");
            watchdog.setDaemon(true);
            watchdog.start();
        }

        if (pending.messageWaiter != null) {
            pending.messageWaiter.trySetSendingId(dialogId, existingSendingIds);
        }
        if (pending.uploadWaiter != null && pending.messageWaiter != null) {
            pending.uploadWaiter.setMessageId(pending.messageWaiter.sendingId);
        }
        return pending;
    }

    /** Upload half of the wait: blocks until this send's file upload completes, fails, times out or aborts. */
    public static int dispatchSendAwaitUpload(PendingSend pending) {
        if (pending == null) {
            return SEND_FAILED;
        }
        DummyFileUploadWaiter uploadWaiter = pending.uploadWaiter;
        SendReceipt receipt = pending.receipt;
        if (uploadWaiter != null) {
            uploadWaiter.await();
            if (receipt != null) receipt.uploadWaitExpired = uploadWaiter.isTimedOut();
        }
        if (pending.aborted.get()) {
            return SEND_UNCERTAIN;
        }
        // v4.66: the bound local sending id is needed for per-item flood evidence
        // matching whatever the outcome - not only on confirmation.
        if (receipt != null && pending.messageWaiter != null) {
            receipt.localId = pending.messageWaiter.sendingId;
        }
        if (uploadWaiter != null && uploadWaiter.hasFailed()) {
            return uploadWaiter.isTimedOut() ? SEND_UNCERTAIN : SEND_FAILED;
        }
        return SEND_CONFIRMED;
    }

    /** Delivery half: after the upload phase, wait for the bound message's own server ack. */
    public static int dispatchSendAwaitMessage(PendingSend pending, int uploadResult) {
        if (pending == null) {
            return SEND_FAILED;
        }
        if (uploadResult != SEND_CONFIRMED) {
            return uploadResult;
        }
        DummyMessageWaiter messageWaiter = pending.messageWaiter;
        SendReceipt receipt = pending.receipt;
        if (pending.aborted.get()) {
            return SEND_UNCERTAIN;
        }
        int result = SEND_CONFIRMED;
        if (messageWaiter != null) {
            messageWaiter.await();
            if (receipt != null) receipt.deliveryWaitExpired = messageWaiter.isTimedOut();
            if (messageWaiter.hasFailed()) {
                result = messageWaiter.isTimedOut() ? SEND_UNCERTAIN : SEND_FAILED;
            }
        }
        if (result == SEND_CONFIRMED && receipt != null && messageWaiter != null) {
            receipt.localId = messageWaiter.sendingId;
            receipt.serverId = messageWaiter.confirmedServerId;
            receipt.serverMessage = messageWaiter.confirmedMessage;
            receipt.confirmedAt = messageWaiter.confirmedAt;
        }
        return result;
    }

    public static int dispatchSendAwait(PendingSend pending) {
        return dispatchSendAwaitMessage(pending, dispatchSendAwaitUpload(pending));
    }

    public static int dispatchSendSync(int currentAccount, long targetDialogId, String uploadPath, boolean waitForMessage, boolean waitForUpload, DispatchAction action, SendReceipt receipt, java.util.function.BooleanSupplier abort) {
        return dispatchSendAwait(dispatchSendStart(currentAccount, targetDialogId, uploadPath, waitForMessage, waitForUpload, action, receipt, abort));
    }

    private static long resolveDialogId(int currentAccount, long targetDialogId) {
        TLRPC.InputPeer inputPeer = MessagesController.getInstance(currentAccount).getInputPeer(targetDialogId);
        return inputPeer != null ? DialogObject.getPeerDialogId(inputPeer) : targetDialogId;
    }

    private static Runnable createLoadAction(int currentAccount, MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return null;
        }

        FileLoader fileLoader = FileLoader.getInstance(currentAccount);
        if (messageObject.getDocument() != null) {
            TLRPC.Document document = messageObject.getDocument();
            return () -> fileLoader.loadFile(document, messageObject, FileLoader.PRIORITY_NORMAL, 0);
        }

        if (messageObject.isPhoto()) {
            TLRPC.Photo photo = MessageObject.getPhoto(messageObject.messageOwner);
            if (photo == null) {
                return null;
            }
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize(true));
            ImageLocation imageLocation = size != null ? ImageLocation.getForPhoto(size, photo) : null;
            if (imageLocation == null) {
                return null;
            }
            return () -> fileLoader.loadFile(imageLocation, messageObject, null, FileLoader.PRIORITY_NORMAL, 0);
        }

        if (messageObject.isVideo() && messageObject.messageOwner.media instanceof TLRPC.TL_messageMediaVideo_old) {
            TLRPC.TL_messageMediaVideo_old videoMedia = (TLRPC.TL_messageMediaVideo_old) messageObject.messageOwner.media;
            if (videoMedia.video_unused == null || videoMedia.video_unused.thumb == null) {
                return null;
            }
            ImageLocation imageLocation = ImageLocation.getForObject(videoMedia.video_unused.thumb, messageObject.messageOwner);
            if (imageLocation == null) {
                return null;
            }
            return () -> fileLoader.loadFile(imageLocation, messageObject.messageOwner, "jpg", FileLoader.PRIORITY_NORMAL, 0);
        }

        return null;
    }

    private static boolean hasLocalCopy(int currentAccount, MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return false;
        }
        String path = AyuAttachments.getInstance(currentAccount).getExistingPath(messageObject, false);
        if (TextUtils.isEmpty(path) || "/".equals(path)) {
            return false;
        }
        File file = new File(path);
        return file.exists() && !file.isDirectory();
    }

    private static boolean allLocalCopiesReady(int currentAccount, ArrayList<MessageObject> messages) {
        if (messages == null) {
            return true;
        }
        for (int i = 0; i < messages.size(); i++) {
            MessageObject messageObject = messages.get(i);
            if (AyuMessageUtils.isMediaDownloadable(messageObject, false) && !hasLocalCopy(currentAccount, messageObject)) {
                return false;
            }
        }
        return true;
    }

    private static String getDownloadTrackingKey(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return null;
        }
        if (messageObject.getDocument() != null) {
            return FileLoader.getAttachFileName(messageObject.getDocument());
        }
        if (messageObject.isPhoto()) {
            TLRPC.Photo photo = MessageObject.getPhoto(messageObject.messageOwner);
            if (photo == null) {
                return null;
            }
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize(true));
            return size != null ? FileLoader.getAttachFileName(size) : null;
        }
        if (messageObject.isVideo() && messageObject.messageOwner.media instanceof TLRPC.TL_messageMediaVideo_old) {
            TLRPC.TL_messageMediaVideo_old videoMedia = (TLRPC.TL_messageMediaVideo_old) messageObject.messageOwner.media;
            if (videoMedia.video_unused != null && videoMedia.video_unused.thumb != null) {
                return FileLoader.getAttachFileName(videoMedia.video_unused.thumb);
            }
        }
        return null;
    }

    private static boolean needsLocalCopy(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return false;
        }
        if (messageObject.type == MessageObject.TYPE_TEXT || messageObject.isAnimatedEmoji()) {
            return false;
        }
        if (messageObject.isPhoto() || messageObject.isVideo() || messageObject.isGif()) {
            return true;
        }
        if (messageObject.isAyuDeleted()) {
            return messageObject.getDocument() != null;
        }
        return messageObject.getDocument() != null && !messageObject.isSticker() && !messageObject.isAnimatedSticker();
    }
}
