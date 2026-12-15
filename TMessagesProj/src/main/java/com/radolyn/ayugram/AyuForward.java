package com.radolyn.ayugram;

import android.text.TextUtils;
import android.util.LongSparseArray;

import com.radolyn.ayugram.controllers.AyuAttachments;
import com.radolyn.ayugram.controllers.AyuMapper;
import com.radolyn.ayugram.utils.AyuMessageUtils;
import com.radolyn.ayugram.utils.seq.AyuSequentialUtils;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.SendMessageChatArguments;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessageSuggestionParams;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ChatActivity;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;


public class AyuForward {

    private static final DispatchQueue forwardQueue = new DispatchQueue("AyuForwardQueue");
    private static final ConcurrentHashMap<Long, AyuForward> activeForwards = new ConcurrentHashMap<>();

    private static final int STATUS_IDLE = 0;
    private static final int STATUS_LOADING = 1;
    private static final int STATUS_FORWARDING = 2;
    private static final int STATUS_REFRESH_MASK_BASE = 1 << 30;

    private static final class CaptionPayload {
        final String text;
        final ArrayList<TLRPC.MessageEntity> entities;

        CaptionPayload(String text, ArrayList<TLRPC.MessageEntity> entities) {
            this.text = text;
            this.entities = entities;
        }

        boolean hasText() {
            return !TextUtils.isEmpty(text);
        }
    }

    private static final class ForwardGroupInfo {
        final long groupToken;
        final int firstMessageId;
        int totalCount;
        int remainingCount;
        boolean captionAbove;
        int uniqueCaptionSourceId;
        boolean multipleCaptionSources;
        CaptionPayload uniqueCaption;

        ForwardGroupInfo(long groupToken, int firstMessageId) {
            this.groupToken = groupToken;
            this.firstMessageId = firstMessageId;
        }
    }

    private static final class ForwardGroupState {
        final Long groupToken;
        final boolean firstItem;
        final boolean finalItem;
        final boolean moveCaptionToFirstItem;
        final int uniqueCaptionSourceId;
        final boolean preserveOwnCaption;
        final boolean captionAbove;
        final CaptionPayload groupCaption;

        ForwardGroupState(Long groupToken, boolean firstItem, boolean finalItem, boolean moveCaptionToFirstItem, int uniqueCaptionSourceId, boolean preserveOwnCaption, boolean captionAbove, CaptionPayload groupCaption) {
            this.groupToken = groupToken;
            this.firstItem = firstItem;
            this.finalItem = finalItem;
            this.moveCaptionToFirstItem = moveCaptionToFirstItem;
            this.uniqueCaptionSourceId = uniqueCaptionSourceId;
            this.preserveOwnCaption = preserveOwnCaption;
            this.captionAbove = captionAbove;
            this.groupCaption = groupCaption;
        }
    }

    public interface CompletionCallback {
        void onComplete(boolean shouldContinue);
    }

    public interface ItemListener {
        void onItemStart(MessageObject messageObject);
        /** result: AyuSequentialUtils.SEND_CONFIRMED / SEND_UNCERTAIN / SEND_FAILED */
        void onItemDone(MessageObject messageObject, int result);
    }

    private volatile ItemListener itemListener;
    /** Outcome of the last forwardSingleMessage call: AyuSequentialUtils.SEND_*. */
    private volatile int lastItemResult = AyuSequentialUtils.SEND_FAILED;
    private volatile boolean compressOversize;
    private final java.util.concurrent.CopyOnWriteArrayList<File> tempCopies = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Partial files fetched by the range cut download (message id -> sparse MP4 holding only the cut range). */
    private final java.util.HashMap<Integer, File> rangeCutFiles = new java.util.HashMap<>();
    /** Split parts of an unfinished item: kept across runs so a resume can reuse them. */
    private final java.util.HashSet<String> keepForResume = new java.util.HashSet<>();

    /** Queue jobs set this: videos at or over the upload limit are compressed into one MP4 first. */
    public void setCompressOversize(boolean v) {
        compressOversize = v;
    }

    /** Cancel path: resume-keeping is off, so the next deleteTempCopies removes everything. */
    public void clearKeepForResume() {
        keepForResume.clear();
    }

    /** Deletes only compressed copies this forwarder created in the app cache. */
    public void deleteTempCopies() {
        for (File f : tempCopies) {
            if (keepForResume.contains(f.getAbsolutePath())) {
                continue;
            }
            try {
                f.delete();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        tempCopies.clear();
    }

    public static long uploadLimitFor(int account) {
        long test = org.telegram.messenger.ApplicationLoader.applicationContext.getSharedPreferences("locked_transfer", 0).getLong("test_cap_bytes", 0);
        if (test > 0) {
            return test;
        }
        // Fixed 2 GB target for every account, Premium included (user's choice).
        return FileLoader.DEFAULT_MAX_FILE_SIZE;
    }

    public void setItemListener(ItemListener listener) {
        this.itemListener = listener;
    }

    private final ChatActivity parentFragment;
    private final int currentAccount;
    private final MessageObject replyToTopMessage;
    private final String quickReplyShortcut;
    private final int quickReplyShortcutId;
    private final long monoForumPeerId;
    private final MessageSuggestionParams suggestionParams;
    private final AyuMapper mapper;

    private volatile long activeTaskId;
    private volatile long targetDialogId;
    private volatile int currentStatus = STATUS_IDLE;
    private volatile int totalMessages;
    private volatile int sentMessages;
    private volatile int skippedMessages;
    private volatile int currentChunkIndex;
    private volatile int totalChunks = 1;
    private volatile String currentStatusDetail;
    private volatile String lastFailureReason;
    private volatile boolean stopRequested;
    private volatile long transferOwner;

    public void setTransferOwner(long owner) {
        transferOwner = owner;
    }

    private boolean transferOwnerActive() {
        return transferOwner == 0 || org.telegram.messenger.UserConfig.getInstance(currentAccount).getClientUserId() == transferOwner;
    }

    private void dispatchForTransferOwner(Runnable send) {
        if (transferOwnerActive()) send.run();
    }
    private volatile boolean disposed;
    private volatile boolean detached;

    private int statusUpdateVersion;

    public AyuForward(ChatActivity fragment, int account) {
        this(
                fragment,
                account,
                fragment != null ? fragment.getThreadMessage() : null,
                fragment != null ? fragment.quickReplyShortcut : null,
                fragment != null ? fragment.getQuickReplyId() : 0,
                fragment != null ? fragment.getSendMonoForumPeerId() : 0,
                fragment != null ? fragment.getSendMessageSuggestionParams() : null
        );
    }

    public AyuForward(int account, MessageObject replyToTopMessage, int chatMode, String quickReplyShortcut, int quickReplyShortcutId, long monoForumPeerId, MessageSuggestionParams suggestionParams) {
        this(null, account, replyToTopMessage, quickReplyShortcut, quickReplyShortcutId, monoForumPeerId, suggestionParams);
    }

    private AyuForward(ChatActivity fragment, int account, MessageObject replyToTopMessage, String quickReplyShortcut, int quickReplyShortcutId, long monoForumPeerId, MessageSuggestionParams suggestionParams) {
        this.parentFragment = fragment;
        this.currentAccount = account;
        this.replyToTopMessage = replyToTopMessage;
        this.quickReplyShortcut = quickReplyShortcut;
        this.quickReplyShortcutId = quickReplyShortcutId;
        this.monoForumPeerId = monoForumPeerId;
        this.suggestionParams = suggestionParams;
        this.mapper = new AyuMapper(account);
    }

    public static boolean isChatNoForwards(MessageObject messageObject) {
        return AyuMessageUtils.isChatNoForwards(messageObject);
    }

    public static boolean isPeerNoForwards(MessageObject messageObject) {
        return AyuMessageUtils.isPeerNoForwards(messageObject);
    }

    public static boolean canForwardAyuDeletedMessage(MessageObject messageObject) {
        return AyuMessageUtils.canForwardAyuDeletedMessage(messageObject);
    }

    public static boolean isUnforwardable(MessageObject messageObject) {
        return AyuMessageUtils.isUnforwardable(messageObject);
    }

    public static boolean isFullAyuForwardsNeeded(MessageObject messageObject) {
        return AyuMessageUtils.isFullAyuForwardsNeeded(messageObject);
    }

    public static boolean isFullAyuForwardsNeeded(ArrayList<MessageObject> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        return isFullAyuForwardsNeeded(messages.get(0));
    }

    public static boolean isAyuForwardNeeded(MessageObject messageObject) {
        return AyuMessageUtils.canForwardAyuDeletedMessage(messageObject)
                || AyuMessageUtils.isUnforwardable(messageObject);
    }

    public static boolean isAyuForwardNeeded(ArrayList<MessageObject> messages) {
        if (messages == null) {
            return false;
        }
        for (int i = 0; i < messages.size(); i++) {
            if (isAyuForwardNeeded(messages.get(i))) {
                return true;
            }
        }
        return false;
    }

    public static boolean isForwardingToDialog(long dialogId) {
        AyuForward forward = activeForwards.get(dialogId);
        return forward != null && forward.isForwarding();
    }

    public static boolean isForwardingToDialog(int currentAccount, long dialogId) {
        return isForwardingToDialog(dialogId);
    }

    public static boolean requestStopForDialog(long dialogId) {
        AyuForward forward = activeForwards.get(dialogId);
        if (forward != null) {
            forward.requestStop();
            return true;
        }
        return false;
    }

    public static boolean requestStopForDialog(int currentAccount, long dialogId) {
        return requestStopForDialog(dialogId);
    }

    public static String getStatusForDialog(long dialogId) {
        AyuForward forward = activeForwards.get(dialogId);
        return forward != null ? forward.getForwardingStatus() : null;
    }

    public static String getStatusForDialog(int currentAccount, long dialogId) {
        return getStatusForDialog(dialogId);
    }


    public static String consumeFailureReasonForDialog(long dialogId) {
        AyuForward forward = activeForwards.get(dialogId);
        return forward != null ? forward.consumeLastFailureReason() : null;
    }

    public void dispose() {
        disposed = true;
        detached = true;
        stopRequested = true;
        synchronized (this) {
            if (activeTaskId == 0L) {
                clearRunStateLocked();
            }
        }
        lastFailureReason = null;
        notifyStatusChanged();
    }

    public void requestStop() {
        if (disposed || !isForwarding()) {
            return;
        }
        stopRequested = true;
        notifyStatusChanged();
    }

    public void detachFromFragment() {
        detached = true;
    }

    public boolean isForwarding() {
        return activeTaskId != 0L && !stopRequested;
    }

    public synchronized String consumeLastFailureReason() {
        String reason = lastFailureReason;
        lastFailureReason = null;
        return reason;
    }


    public String getForwardingStatus() {
        if (!isForwarding()) {
            return null;
        }
        if (currentStatus == STATUS_LOADING) {
            return TextUtils.isEmpty(currentStatusDetail)
                    ? LocaleController.getString(R.string.ForceForwardStatusPreparingMedia)
                    : currentStatusDetail;
        }

        String progress = LocaleController.formatString(R.string.ForceForwardStatusSentCount, sentMessages, totalMessages);
        if (totalChunks > 1) {
            progress = progress + " | " + LocaleController.formatString(R.string.ForceForwardStatusChunkCount, currentChunkIndex + 1, totalChunks);
        }

        if (currentStatus == STATUS_FORWARDING) {
            String label = TextUtils.isEmpty(currentStatusDetail)
                    ? LocaleController.getString(R.string.ForceForwardStatusForwarding)
                    : currentStatusDetail;
            return label + " " + progress;
        }

        return null;
    }

    public void forwardMessages(ArrayList<MessageObject> messagesToSend, long targetDialogId, boolean showUndo, boolean hideCaption, boolean notify, int scheduleDate, long payStars, CompletionCallback onComplete) {
        forwardMessages(messagesToSend, targetDialogId, showUndo, hideCaption, notify, scheduleDate, payStars, 0, 1, onComplete);
    }

    public void forwardMessages(ArrayList<MessageObject> messagesToSend, long targetDialogId, boolean showUndo, boolean hideCaption, boolean notify, int scheduleDate, long payStars, int chunkIndex, int chunkCount, CompletionCallback onComplete) {
        if (disposed || messagesToSend == null || messagesToSend.isEmpty() || (!detached && parentFragment != null && parentFragment.getParentActivity() == null)) {
            setFailureReason(null);
            runCompletion(onComplete, false);
            return;
        }

        ArrayList<MessageObject> request = new ArrayList<>(messagesToSend);
        long taskId = startRun(request.size(), targetDialogId, chunkIndex, chunkCount);
        forwardQueue.postRunnable(() -> executeForward(request, targetDialogId, hideCaption, notify, scheduleDate, payStars, taskId, onComplete));
    }

    private void executeForward(ArrayList<MessageObject> messages, long targetDialogId, boolean hideCaption, boolean notify, int scheduleDate, long payStars, long taskId, CompletionCallback onComplete) {
        try {
            if (!ensureTaskCanProceed(taskId, onComplete)) {
                return;
            }

            boolean fullAyuForwardsNeeded = isFullAyuForwardsNeeded(messages);
            ArrayList<MessageObject> pendingDownloads = collectPendingDownloads(messages, fullAyuForwardsNeeded);
            // Range cut download (opt-in switch in the custom cut dialog, default OFF): when a cut
            // range is set, a video that is not on the phone yet is fetched as a partial file
            // holding only the moov plus the bytes of the cut range, and the cut then runs on
            // that. Any failure falls back to the normal full download.
            android.content.SharedPreferences rcPrefs = org.telegram.messenger.ApplicationLoader.applicationContext
                    .getSharedPreferences("locked_transfer", 0);
            long rcStartUs = rcPrefs.getLong("cut_start_us", -1);
            long rcEndUs = rcPrefs.getLong("cut_end_us", -1);
            if (rcStartUs >= 0 && rcPrefs.getBoolean("cut_range_download", true) && !pendingDownloads.isEmpty()) {
                ArrayList<MessageObject> fullOnly = new ArrayList<>();
                for (MessageObject pm : pendingDownloads) {
                    boolean ranged = false;
                    if (pm != null && pm.isVideo() && !pm.isGif() && pm.getDocument() != null && pm.getDocument().size > 0) {
                        updateLoadingState("Downloading only the cut range...");
                        File out = new File(org.telegram.messenger.ApplicationLoader.applicationContext.getCacheDir(), "lt_range_" + pm.getId() + "_" + System.currentTimeMillis() + ".mp4");
                        com.radolyn.ayugram.transfer.RangeCutDownloader.Result rr = com.radolyn.ayugram.transfer.RangeCutDownloader.fetch(currentAccount, pm, rcStartUs, rcEndUs, out);
                        if (rr != null && rr.ok && rr.file != null && rr.file.exists()) {
                            rangeCutFiles.put(pm.getId(), rr.file);
                            tempCopies.add(rr.file);
                            ranged = true;
                            FileLog.d("range cut download ok for message " + pm.getId() + ": " + (rr.fetchedBytes >> 20) + " MB fetched of " + (pm.getSize() >> 20) + " MB");
                        } else {
                            if (out.exists()) {
                                out.delete();
                            }
                            FileLog.d("range cut download skipped full fallback for message " + pm.getId() + ": " + (rr != null ? rr.reason : "no result"));
                        }
                    }
                    if (!ranged) {
                        fullOnly.add(pm);
                    }
                }
                pendingDownloads = fullOnly;
            }
            if (!pendingDownloads.isEmpty()) {
                updateLoadingState(LocaleController.getString(R.string.ForceForwardStatusWaitingDownloads));
                AyuSequentialUtils.loadDocumentsSync(currentAccount, pendingDownloads, () -> stopRequested || disposed);
                if (!ensureTaskCanProceed(taskId, onComplete)) {
                    return;
                }
            }

            LongSparseArray<ForwardGroupInfo> groupInfos = new LongSparseArray<>();
            prepareGroupState(messages, groupInfos);
            totalMessages = messages.size();
            sentMessages = 0;
            skippedMessages = 0;
            updateForwardingState(LocaleController.getString(R.string.ForceForwardStatusStarting));

            for (int i = 0; i < messages.size(); i++) {
                if (!ensureTaskCanProceed(taskId, onComplete)) {
                    return;
                }
                // v4.66: rate-limit gate - a known FLOOD_WAIT pauses dispatch instead of
                // failing every remaining item one by one. Waits the exact duration, then
                // continues in order. Pause/Cancel still interrupts the wait.
                while (com.radolyn.ayugram.transfer.FloodWaitTracker.isActive(currentAccount) && !stopRequested && !disposed) {
                    updateForwardingState("Telegram rate limit - " + com.radolyn.ayugram.transfer.FloodWaitTracker.remainingSeconds(currentAccount) + " s left, continuing automatically...");
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (!ensureTaskCanProceed(taskId, onComplete)) {
                    return;
                }
                MessageObject messageObject = messages.get(i);
                if (messageObject == null || messageObject.messageOwner == null) {
                    onMessageSkipped();
                    continue;
                }

                ForwardGroupState groupState = consumeGroupState(messageObject, groupInfos);
                if (groupState.groupToken != null) {
                    // v4.77: stage and dispatch the whole album first, then await each part's
                    // own ack in order. Waiting per part deadlocks the group: Telegram's
                    // grouped send only assembles once the final part is uploaded.
                    int groupEnd = forwardAlbumGroup(messages, i, groupInfos, targetDialogId,
                            hideCaption, notify, scheduleDate, payStars, groupState, taskId, onComplete);
                    if (groupEnd < 0) {
                        return;
                    }
                    i = groupEnd;
                    continue;
                }
                ItemListener il = itemListener;
                if (il != null) {
                    il.onItemStart(messageObject);
                }
                boolean itemOk = forwardSingleMessage(messageObject, targetDialogId, hideCaption, notify, scheduleDate, payStars, groupState);
                int itemResult = lastItemResult;
                if (!itemOk) {
                    if (il != null) {
                        il.onItemDone(messageObject, itemResult);
                    }
                    onMessageSkipped();
                    if (itemResult == AyuSequentialUtils.SEND_UNCERTAIN) {
                        // Slow upload: the message may still land in the background.
                        // Stop the run here instead of piling more items into the unknown.
                        failRun(taskId, lastFailureReason != null ? lastFailureReason : "Upload could not be confirmed (slow connection). The message may still arrive - check the chat, then Resend uncertain.", onComplete);
                        return;
                    }
                    continue;
                }
                if (il != null) {
                    il.onItemDone(messageObject, AyuSequentialUtils.SEND_CONFIRMED);
                }
                onMessageSent();
            }

            finishRun(taskId, true, onComplete);
        } catch (Exception e) {
            FileLog.e(e);
            failRun(taskId, LocaleController.getString(R.string.ForceForwardFailed), onComplete);
        }
    }

    /**
     * v4.77: stage and dispatch every part of an album group, then await each part's own
     * confirmation in order. Per-part no-ack = not-sent is unchanged: every part keeps its
     * own bound waiters and its own outcome. Returns the index of the last group part, or
     * -1 when the run stopped (fail/stop already handled inside).
     */
    private int forwardAlbumGroup(ArrayList<MessageObject> messages, int first, LongSparseArray<ForwardGroupInfo> groupInfos,
                                  long targetDialogId, boolean hideCaption, boolean notify, int scheduleDate, long payStars,
                                  ForwardGroupState firstState, long taskId, CompletionCallback onComplete) {
        long groupId = messages.get(first).getGroupId();
        ArrayList<MessageObject> parts = new ArrayList<>();
        ArrayList<ForwardGroupState> states = new ArrayList<>();
        parts.add(messages.get(first));
        states.add(firstState);
        int j = first + 1;
        while (j < messages.size()) {
            MessageObject next = messages.get(j);
            if (next == null || next.messageOwner == null || next.getGroupId() != groupId) {
                break;
            }
            parts.add(next);
            states.add(consumeGroupState(next, groupInfos));
            j++;
        }
        final int total = parts.size();

        // Stage every part: Telegram assembles the album's grouped send only once the final
        // part is uploaded, so no part may wait for its ack before the rest are dispatched.
        ArrayList<PendingDispatch> pending = new ArrayList<>();
        for (int k = 0; k < total; k++) {
            if (!ensureTaskCanProceed(taskId, onComplete)) {
                return -1;
            }
            MessageObject part = parts.get(k);
            ItemListener il = itemListener;
            if (il != null) {
                il.onItemStart(part);
            }
            com.radolyn.ayugram.transfer.LockedTransferRunner.setStageStatus("Staging album part " + (k + 1) + "/" + total + "...");
            groupDispatchCollector = new ArrayList<>();
            boolean dispatched = forwardSingleMessage(part, targetDialogId, hideCaption, notify, scheduleDate, k == 0 ? payStars : 0, states.get(k));
            ArrayList<PendingDispatch> staged = groupDispatchCollector;
            groupDispatchCollector = null;
            PendingDispatch pd;
            if (!staged.isEmpty()) {
                pd = staged.get(0);
            } else {
                // Resolved synchronously (missing file, split sub-flow, unsupported media):
                // keep its real outcome instead of a staged handle.
                pd = new PendingDispatch();
                pd.preResolved = true;
                pd.preResult = dispatched ? AyuSequentialUtils.SEND_CONFIRMED : lastItemResult;
            }
            pending.add(pd);
            if (stopRequested || disposed) {
                break;
            }
        }

        // v4.78 phase 1: every part's UPLOAD resolves before any delivery clock runs.
        // Telegram's grouped send only assembles once the final part is uploaded, so a
        // delivery deadline started earlier cannot be met by a large album (live: 10x190MB
        // expired part 1's 300 s window while parts 2-10 were still uploading).
        int[] uploadResults = new int[pending.size()];
        for (int k = 0; k < pending.size(); k++) {
            com.radolyn.ayugram.transfer.LockedTransferRunner.setStageStatus("Waiting for album uploads: " + k + "/" + pending.size() + " done");
            uploadResults[k] = dispatchParamsAwaitUpload(pending.get(k));
        }

        // Phase 2: the group can now assemble; confirmations land together. Await each part's
        // own ack in order; every part is accounted even when an earlier part goes uncertain,
        // because already-dispatched parts may still land.
        boolean anyUncertain = false;
        int confirmedCount = 0;
        for (int k = 0; k < pending.size(); k++) {
            MessageObject part = parts.get(k);
            PendingDispatch pd = pending.get(k);
            com.radolyn.ayugram.transfer.LockedTransferRunner.setStageStatus("Waiting for album confirmations: " + confirmedCount + "/" + total);
            if (pd.observed != null) {
                albumStage = pd.observed;
            }
            int res = dispatchParamsAwaitMessage(pd, uploadResults[k]);
            ItemListener il = itemListener;
            if (il != null) {
                il.onItemDone(part, res);
            }
            if (res == AyuSequentialUtils.SEND_CONFIRMED) {
                confirmedCount++;
                onMessageSent();
            } else {
                onMessageSkipped();
                if (res == AyuSequentialUtils.SEND_UNCERTAIN) {
                    anyUncertain = true;
                }
            }
        }
        if (anyUncertain) {
            failRun(taskId, "Delivery could not be confirmed for at least one album item. Uncertain items may still arrive - check the chat, then Resend uncertain.", onComplete);
            return -1;
        }
        return j - 1;
    }

    private boolean forwardSingleMessage(MessageObject messageObject, long targetDialogId, boolean hideCaption, boolean notify, int scheduleDate, long payStars, ForwardGroupState groupState) {
        lastItemResult = AyuSequentialUtils.SEND_FAILED;
        lastItemFloodRejected = false;
        String sourceText = resolveMessageText(messageObject);
        boolean mediaDownloadable = AyuMessageUtils.isMediaDownloadable(messageObject, false);
        if (TextUtils.isEmpty(sourceText) && !mediaDownloadable) {
            return false;
        }

        boolean hasMediaSpoilers = messageObject.hasMediaSpoilers() && !messageObject.isHiddenSensitive();
        boolean invertMedia = messageObject.messageOwner != null && messageObject.messageOwner.invert_media;
        TLRPC.Document document = messageObject.getDocument();
        TLRPC.Photo photo = MessageObject.getPhoto(messageObject.messageOwner);

        if (messageObject.isSticker() || messageObject.isAnimatedSticker()) {
            updateForwardingState(LocaleController.getString(R.string.ForceForwardStatusStickerCopy));
            return sendStickerSync(messageObject, targetDialogId, notify, scheduleDate, payStars);
        }

        if (!mediaDownloadable) {
            updateForwardingState(LocaleController.getString(R.string.ForceForwardStatusTextCopy));
            return sendTextSync(messageObject, sourceText, targetDialogId, notify, scheduleDate, payStars);
        }

        // v4.56: EVERY item waits for its real server ack before it may count as sent.
        // Album members used to skip both waits, so they were counted as sent the moment
        // the request was dispatched - silent losses nobody could see (live: 11 "sent",
        // 1 arrived). Albums now send serially; the groupToken still groups them visually.
        boolean waitForMessage = true;
        boolean waitForUpload = true;
        Long groupToken = groupState.groupToken;
        File file = resolveExistingFile(messageObject);

        if (document != null) {
            if (file == null) {
                setFailureReason("The source file is not on the phone (download missing or failed).");
                return false;
            }

            updateForwardingState(groupToken != null
                    ? (messageObject.isVideo() || messageObject.isGif()
                    ? LocaleController.getString(R.string.ForceForwardStatusMediaGroup)
                    : LocaleController.getString(R.string.ForceForwardStatusDocumentGroup))
                    : (messageObject.isVideo() || messageObject.isGif()
                    ? LocaleController.getString(R.string.ForceForwardStatusMediaCopy)
                    : LocaleController.getString(R.string.ForceForwardStatusDocumentCopy)));

            boolean compressed = false;
            // Compressed/cut cache copy kept for resume (deleted only on a confirmed send
            // or an explicit cancel) - a retry reuses it instead of re-encoding for ~30 min.
            String compressedKeepPath = null;
            if (compressOversize && messageObject.isVideo() && !messageObject.isGif()) {
                long limit = uploadLimitFor(currentAccount);
                if (file.length() >= limit) {
                    // Splitting is opt-in (Locked transfers screen switch, default OFF):
                    // the default for over-limit videos is conversion into one MP4, per the
                    // approved blueprint. An already-split resumed job always continues as split.
                    com.radolyn.ayugram.transfer.LockedTransferJob rjPref = com.radolyn.ayugram.transfer.LockedTransferRunner.getCurrent();
                    boolean splitOptIn = org.telegram.messenger.ApplicationLoader.applicationContext
                            .getSharedPreferences("locked_transfer", 0).getBoolean("split_oversize_lossless", false);
                    boolean splitResume = rjPref != null && rjPref.splitMsgId == messageObject.getId() && rjPref.splitParts > 1;
                    // Custom cut (opt-in, Locked transfers screen): a set Start cuts the chosen
                    // range first - Fast = lossless keyframe cut, Exact = re-encode of just the
                    // range. If the cut result is still over the limit, the normal rule below
                    // (split switch, else convert) applies to the CUT piece, so nothing outside
                    // the chosen range is ever sent. Resumed split jobs always continue as split.
                    android.content.SharedPreferences cutPrefs = org.telegram.messenger.ApplicationLoader.applicationContext
                            .getSharedPreferences("locked_transfer", 0);
                    long cutStartUs = cutPrefs.getLong("cut_start_us", -1);
                    long cutEndUs = cutPrefs.getLong("cut_end_us", -1);
                    boolean cutExact = cutPrefs.getBoolean("cut_exact", false);
                    boolean cutHandled = false;
                    if (cutStartUs >= 0 && !splitResume) {
                        File cutFile = new File(org.telegram.messenger.ApplicationLoader.applicationContext.getCacheDir(), "lt_cut_" + messageObject.getId() + "_" + System.currentTimeMillis() + ".mp4");
                        tempCopies.add(cutFile);
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setVideoCompressionActive(true);
                        try {
                            if (cutExact) {
                                updateForwardingState("Cutting the chosen range (Exact - re-encoding)...");
                                com.radolyn.ayugram.transfer.LockedTransferRunner.setChosenPath("custom cut, Exact mode (re-encoding the range)");
                                org.telegram.messenger.video.OversizeCompressor.Result xr = org.telegram.messenger.video.OversizeCompressor.compressRange(
                                        file.getAbsolutePath(), cutFile, limit, cutStartUs, cutEndUs);
                                if (xr.ok && xr.file != null && xr.file.length() > 0) {
                                    file = xr.file;
                                    if (file.length() < limit) {
                                        compressed = true;
                                        compressedKeepPath = file.getAbsolutePath();
                                        keepForResume.add(compressedKeepPath);
                                        cutHandled = true;
                                        com.radolyn.ayugram.transfer.LockedTransferRunner.setStageStatus("Custom cut (Exact) done: " + (file.length() >> 20) + " MB. Starting the upload.");
                                    } else {
                                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Exact cut is still over the limit - the normal rule applies to the cut range");
                                    }
                                } else {
                                    com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Exact cut failed (" + (xr.reason == null ? "unknown" : xr.reason) + ") - the normal rule applies to the whole video");
                                }
                            } else {
                                updateForwardingState("Cutting the chosen range (Fast - lossless)...");
                                com.radolyn.ayugram.transfer.LockedTransferRunner.setChosenPath("custom cut, Fast mode (lossless, snaps to keyframes)");
                                org.telegram.messenger.video.LosslessVideoSplitter.CutResult cutRes = org.telegram.messenger.video.LosslessVideoSplitter.cut(
                                        file.getAbsolutePath(), cutFile, cutStartUs, cutEndUs);
                                if (cutRes.ok) {
                                    com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Custom cut snapped to keyframes: "
                                            + formatCutTime(cutRes.snappedStartUs) + " - " + formatCutTime(cutRes.snappedEndUs));
                                    file = cutRes.file;
                                    if (file.length() < limit) {
                                        compressed = true;
                                        compressedKeepPath = file.getAbsolutePath();
                                        keepForResume.add(compressedKeepPath);
                                        cutHandled = true;
                                        com.radolyn.ayugram.transfer.LockedTransferRunner.setStageStatus("Custom cut done: " + (file.length() >> 20) + " MB. Starting the upload.");
                                    } else {
                                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Cut range is still over the limit - the normal rule applies to the cut range");
                                    }
                                } else {
                                    com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Custom cut failed (" + (cutRes.reason == null ? "unknown" : cutRes.reason) + ") - the normal rule applies to the whole video");
                                }
                            }
                        } finally {
                            com.radolyn.ayugram.transfer.LockedTransferRunner.setVideoCompressionActive(false);
                        }
                    }
                    if (!cutHandled) {
                    org.telegram.messenger.video.LosslessVideoSplitter.SplitResult sr = null;
                    if (splitOptIn || splitResume) {
                    // Lossless split into parts under the limit (stream copy,
                    // keyframe cuts, minutes instead of an hours-long re-encode). Conversion
                    // below remains the fallback when the file cannot be split.
                    com.radolyn.ayugram.transfer.LockedTransferRunner.resetDisplay();
                    int msgId = messageObject.getId();
                    com.radolyn.ayugram.transfer.LockedTransferJob rj = com.radolyn.ayugram.transfer.LockedTransferRunner.getCurrent();
                    java.util.ArrayList<File> resumedParts = null;
                    if (rj != null && rj.splitMsgId == msgId && rj.splitParts > 1
                            && rj.splitStates != null && rj.splitStates.length() == rj.splitParts) {
                        java.io.File cacheDir = org.telegram.messenger.ApplicationLoader.applicationContext.getCacheDir();
                        String partBase = file.getName().replaceFirst("(\\.[^.]*)?$", "");
                        java.util.ArrayList<File> cand = new java.util.ArrayList<>();
                        boolean allPresent = true;
                        for (int p = 0; p < rj.splitParts; p++) {
                            java.io.File pf = new java.io.File(cacheDir, partBase + "_part" + (p + 1) + "of" + rj.splitParts + ".mp4");
                            if (!pf.exists() || pf.length() == 0) {
                                allPresent = false;
                                break;
                            }
                            cand.add(pf);
                        }
                        if (allPresent) {
                            resumedParts = cand;
                        } else {
                            rj.clearSplit();
                            com.radolyn.ayugram.transfer.LockedTransferStore.changed();
                        }
                    }
                    updateForwardingState(resumedParts != null
                            ? "Reusing the existing split, continuing the upload..."
                            : "Splitting the video into parts under the limit (no conversion)...");
                    try {
                        int vw = 0, vh = 0, vd = 0;
                        // duration is double in this TL schema; cast once below.
                        if (document != null) {
                            for (org.telegram.tgnet.TLRPC.DocumentAttribute a : document.attributes) {
                                if (a instanceof org.telegram.tgnet.TLRPC.TL_documentAttributeVideo) {
                                    vw = a.w; vh = a.h; vd = (int) a.duration;
                                }
                            }
                        }
                        String codec = document != null && document.mime_type != null
                                ? document.mime_type.replace("video/", "").toUpperCase() : "?";
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setSourceInfo(
                                (vw > 0 ? vw + "x" + vh + " " : "") + codec + " · "
                                + (file.length() >> 20) + " MB · " + (vd / 60) + ":" + String.format("%02d", vd % 60));
                    } catch (Throwable ignore) {}
                    if (resumedParts != null) {
                        sr = new org.telegram.messenger.video.LosslessVideoSplitter.SplitResult();
                        sr.ok = true;
                        sr.parts = resumedParts;
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setChosenPath("lossless split (resumed - reusing the existing parts)");
                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Split reused - continuing at part " + (rj.firstUnsentPart(msgId) + 1) + "/" + rj.splitParts);
                    } else {
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setChosenPath("lossless split (no re-encode)");
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setVideoCompressionActive(true);
                        try {
                            sr = org.telegram.messenger.video.LosslessVideoSplitter.split(
                                    file.getAbsolutePath(),
                                    org.telegram.messenger.ApplicationLoader.applicationContext.getCacheDir(),
                                    limit);
                        } finally {
                            com.radolyn.ayugram.transfer.LockedTransferRunner.setVideoCompressionActive(false);
                        }
                    }
                    if (sr.ok && sr.parts.size() > 1) {
                        boolean captionTooLong = !hideCaption && !TextUtils.isEmpty(sourceText)
                                && sourceText.length() + 12 > maxCaptionLength();
                        tempCopies.addAll(sr.parts);
                        for (File pf : sr.parts) keepForResume.add(pf.getAbsolutePath());
                        int n = sr.parts.size();
                        long totalBytes = 0;
                        for (File pf : sr.parts) totalBytes += pf.length();
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setPartsTotal(n, totalBytes);
                        if (resumedParts == null) {
                            com.radolyn.ayugram.transfer.LockedTransferRunner.noteSplitReady(msgId, n);
                        }
                        int failedParts = 0;
                        for (int i = 0; i < n; i++) {
                            if (stopRequested) {
                                break;
                            }
                            File part = sr.parts.get(i);
                            if (rj != null && rj.isPartSent(msgId, i)) {
                                com.radolyn.ayugram.transfer.LockedTransferRunner.notePartPreSent(i, part.length());
                                continue;
                            }
                            String base = hideCaption ? null : sourceText;
                            String suffix = " (Part " + (i + 1) + "/" + n + ")";
                            // Over-long captions are rejected by the server (caption limit
                            // 1024/2048), which used to doom EVERY part. Long captions ride
                            // as a separate text message after the last part instead.
                            String cap = base == null ? null
                                    : (captionTooLong ? suffix.trim() : base + suffix);
                            updateForwardingState("Uploading part " + (i + 1) + "/" + n + " (lossless split)...");
                            com.radolyn.ayugram.transfer.LockedTransferRunner.setUploadLabel("part " + (i + 1) + "/" + n + ",");
                            com.radolyn.ayugram.transfer.LockedTransferRunner.notePartUploading(i, 0);
                            SendMessagesHelper.SendMessageParams partParams = buildOriginalDocumentParams(
                                    messageObject,
                                    document,
                                    part,
                                    cap,
                                    null,
                                    targetDialogId,
                                    notify,
                                    scheduleDate,
                                    null,
                                    i == n - 1 && groupState.finalItem,
                                    hasMediaSpoilers,
                                    invertMedia,
                                    part.getName()
                            );
                            if (partParams != null && partParams.document != null) {
                                partParams.document.mime_type = "video/mp4";
                            }
                            int partRes = dispatchParamsSync(partParams, part.getAbsolutePath(), targetDialogId,
                                    i == 0 ? payStars : 0, true, true);
                            com.radolyn.ayugram.transfer.LockedTransferRunner.notePartDone(i, partRes == AyuSequentialUtils.SEND_CONFIRMED, part.length());
                            if (partRes != AyuSequentialUtils.SEND_CONFIRMED) {
                                if (partRes == AyuSequentialUtils.SEND_UNCERTAIN) {
                                    setFailureReason("Part " + (i + 1) + "/" + n + " could not be confirmed (slow upload) - it may still arrive. Check the chat, then Resend uncertain: sent parts are kept.");
                                    lastItemResult = AyuSequentialUtils.SEND_UNCERTAIN;
                                    return false;
                                }
                                failedParts++;
                                com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Part " + (i + 1) + "/" + n + " failed - continuing with the next part");
                            }
                        }
                        if (stopRequested) {
                            return false;
                        }
                        if (failedParts > 0) {
                            setFailureReason(failedParts + " of " + n + " parts failed to send. Tap Retry failed: it continues at the missing parts, sent parts are kept.");
                            return false;
                        }
                        for (File pf : sr.parts) keepForResume.remove(pf.getAbsolutePath());
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setStageStatus(
                                "Split losslessly into " + n + " parts under the limit (no conversion).");
                        if (captionTooLong) {
                            updateForwardingState("Sending the full caption as a text message...");
                            sendTextSync(messageObject, sourceText, targetDialogId, notify, scheduleDate, payStars);
                        }
                        lastItemResult = AyuSequentialUtils.SEND_CONFIRMED;
                        return true;
                    }
                    }
                    updateForwardingState("Compressing video to fit the upload limit...");
                    File outFile = new File(org.telegram.messenger.ApplicationLoader.applicationContext.getCacheDir(), "lt_compress_" + messageObject.getId() + ".mp4");
                    tempCopies.add(outFile);
                    org.telegram.messenger.video.OversizeCompressor.Result cr;
                    if (outFile.exists() && outFile.length() > 0 && outFile.length() < limit) {
                        // Resume: the previous run's compressed copy survived, reuse it.
                        cr = new org.telegram.messenger.video.OversizeCompressor.Result();
                        cr.ok = true;
                        cr.converted = true;
                        cr.file = outFile;
                        cr.outBytes = outFile.length();
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setChosenPath("convert (resumed - reusing the existing MP4)");
                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent("Reusing the existing compressed video (" + (outFile.length() >> 20) + " MB) - continuing the upload");
                    } else {
                        if (outFile.exists()) {
                            outFile.delete();
                        }
                        com.radolyn.ayugram.transfer.LockedTransferRunner.setVideoCompressionActive(true);
                        com.radolyn.ayugram.transfer.LockedTransferRunner.noteEvent(sr == null
                                ? "Split off - converting the whole video"
                                : "Split did not finish (" + (sr.reason == null ? "unknown" : sr.reason) + ") - converting the whole video");
                        try {
                            cr = org.telegram.messenger.video.OversizeCompressor.compress(file.getAbsolutePath(), outFile, limit);
                        } finally {
                            com.radolyn.ayugram.transfer.LockedTransferRunner.setVideoCompressionActive(false);
                        }
                    }
                    if (!cr.ok || cr.file == null || cr.file.length() >= limit) {
                        FileLog.e("oversize compress failed: " + cr.reason);
                        updateForwardingState("Video could not be compressed under the limit: " + cr.reason);
                        setFailureReason("Video could not be compressed under 2 GB: " + cr.reason);
                        final String failText = "Compression failed: " + cr.reason;
                        org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, failText, android.widget.Toast.LENGTH_LONG).show());
                        return false;
                    }
                    file = cr.file;
                    compressed = true;
                    compressedKeepPath = cr.file.getAbsolutePath();
                    keepForResume.add(compressedKeepPath);
                    final String okText = "Compressed to " + (file.length() >> 20) + " MB. Starting the upload.";
                    com.radolyn.ayugram.transfer.LockedTransferRunner.setStageStatus(okText);
                    org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, okText, android.widget.Toast.LENGTH_LONG).show());
                    }
                }
            }
            boolean captionTooLong = !hideCaption && !TextUtils.isEmpty(sourceText)
                    && sourceText.length() > maxCaptionLength();
            // Opt-in (Locked transfers screen, default OFF): the converted/cut video's
            // caption starts with its file name, so the name is visible in the chat.
            String effectiveText = sourceText;
            String sentName = compressed ? compressedFileName(messageObject, document) : null;
            if (compressed && !hideCaption && !TextUtils.isEmpty(sentName)
                    && org.telegram.messenger.ApplicationLoader.applicationContext
                    .getSharedPreferences("locked_transfer", 0).getBoolean("caption_file_name", false)) {
                effectiveText = TextUtils.isEmpty(sourceText) ? sentName : sentName + "\n" + sourceText;
                captionTooLong = effectiveText.length() > maxCaptionLength();
            }
            SendMessagesHelper.SendMessageParams params = buildOriginalDocumentParams(
                    messageObject,
                    document,
                    file,
                    hideCaption || captionTooLong ? null : effectiveText,
                    hideCaption || captionTooLong ? null : copyEntitiesOrNull(messageObject),
                    targetDialogId,
                    notify,
                    scheduleDate,
                    groupToken,
                    groupState.finalItem,
                    hasMediaSpoilers,
                    invertMedia,
                    sentName
            );
            if (compressed && params != null && params.document != null) {
                params.document.mime_type = "video/mp4";
            }
            if (groupDispatchCollector != null) {
                // v4.77 album staging: dispatch now, confirm at group-await time. The resume
                // copy and the caption follow-up wait for this part's real ack.
                PendingDispatch staged = dispatchParamsStart(params, file.getAbsolutePath(), targetDialogId, payStars, waitForMessage, waitForUpload);
                if (staged != null) {
                    final String keepPath = compressedKeepPath;
                    final boolean captionFollowUp = captionTooLong;
                    final String followUpText = effectiveText;
                    staged.onConfirmed = () -> {
                        if (keepPath != null) {
                            keepForResume.remove(keepPath);
                        }
                        if (captionFollowUp) {
                            updateForwardingState("Sending the full caption as a text message...");
                            sendTextSync(messageObject, followUpText, targetDialogId, notify, scheduleDate, payStars);
                        }
                    };
                    return true;
                }
                lastItemResult = AyuSequentialUtils.SEND_FAILED;
                return false;
            }
            int sendRes = dispatchParamsSync(params, file.getAbsolutePath(), targetDialogId, payStars, waitForMessage, waitForUpload);
            if (sendRes == AyuSequentialUtils.SEND_CONFIRMED) {
                if (compressedKeepPath != null) {
                    keepForResume.remove(compressedKeepPath);
                }
                if (captionTooLong) {
                    updateForwardingState("Sending the full caption as a text message...");
                    sendTextSync(messageObject, effectiveText, targetDialogId, notify, scheduleDate, payStars);
                }
                lastItemResult = AyuSequentialUtils.SEND_CONFIRMED;
                return true;
            }
            lastItemResult = sendRes;
            if (sendRes == AyuSequentialUtils.SEND_UNCERTAIN) {
                setFailureReason("The upload is taking longer than the app can confirm (slow connection). The video may still arrive - check the chat, then Resend uncertain.");
            }
            return false;
        }

        if (photo != null) {
            if (file == null) {
                return false;
            }

            updateForwardingState(groupState.groupToken != null
                    ? LocaleController.getString(R.string.ForceForwardStatusMediaGroup)
                    : LocaleController.getString(R.string.ForceForwardStatusPhotoCopy));

            String caption = TextUtils.isEmpty(photo.caption) ? sourceText : photo.caption;
            if (hideCaption) {
                caption = null;
            }
            SendMessagesHelper.SendMessageParams params = buildOriginalPhotoParams(
                    photo,
                    file,
                    caption,
                    hideCaption ? null : copyEntitiesOrNull(messageObject),
                    targetDialogId,
                    notify,
                    scheduleDate,
                    groupToken,
                    groupState.finalItem,
                    hasMediaSpoilers,
                    invertMedia
            );
            if (groupDispatchCollector != null) {
                PendingDispatch staged = dispatchParamsStart(params, resolvePhotoUploadTrackingPath(params.photo), targetDialogId, payStars, waitForMessage, waitForUpload);
                if (staged != null) {
                    return true;
                }
                lastItemResult = AyuSequentialUtils.SEND_FAILED;
                return false;
            }
            int photoRes = dispatchParamsSync(params, resolvePhotoUploadTrackingPath(params.photo), targetDialogId, payStars, waitForMessage, waitForUpload);
            lastItemResult = photoRes;
            return photoRes == AyuSequentialUtils.SEND_CONFIRMED;
        }

        // v4.56: reachable when the media is neither document nor photo - nothing was
        // sent, so it must NOT count as sent.
        setFailureReason("Unsupported media type - nothing was sent.");
        lastItemResult = AyuSequentialUtils.SEND_FAILED;
        return false;
    }

    private boolean fallbackToText(MessageObject messageObject, String text, long targetDialogId, boolean notify, int scheduleDate, long payStars) {
        if (TextUtils.isEmpty(text)) {
            return false;
        }
        updateForwardingState(LocaleController.getString(R.string.ForceForwardStatusTextFallback));
        return sendTextSync(messageObject, text, targetDialogId, notify, scheduleDate, payStars);
    }

    private void prepareGroupState(ArrayList<MessageObject> messages, LongSparseArray<ForwardGroupInfo> groupInfos) {
        for (int i = 0; i < messages.size(); i++) {
            MessageObject messageObject = messages.get(i);
            if (messageObject == null || messageObject.getGroupId() == 0L) {
                continue;
            }
            long groupId = messageObject.getGroupId();
            ForwardGroupInfo info = groupInfos.get(groupId);
            if (info == null) {
                info = new ForwardGroupInfo(Utilities.random.nextLong(), messageObject.getId());
                groupInfos.put(groupId, info);
            }
            info.totalCount++;
            info.remainingCount++;
        }
    }

    private ForwardGroupState consumeGroupState(MessageObject messageObject, LongSparseArray<ForwardGroupInfo> groupInfos) {
        if (messageObject == null) {
            return new ForwardGroupState(null, false, false, false, 0, true, false, null);
        }
        long groupId = messageObject.getGroupId();
        if (groupId == 0L) {
            return new ForwardGroupState(null, false, false, false, 0, true, false, null);
        }
        ForwardGroupInfo info = groupInfos.get(groupId);
        if (info == null) {
            return new ForwardGroupState(null, false, false, false, 0, true, false, null);
        }
        info.remainingCount--;
        boolean finalItem = info.remainingCount <= 0;
        if (finalItem) {
            groupInfos.remove(groupId);
        }
        return new ForwardGroupState(info.groupToken, false, finalItem, false, 0, true, false, null);
    }

    private ArrayList<MessageObject> collectPendingDownloads(ArrayList<MessageObject> messages, boolean fullAyuForwardsNeeded) {
        ArrayList<MessageObject> result = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            MessageObject messageObject = messages.get(i);
            if (messageObject != null
                    && (fullAyuForwardsNeeded || AyuMessageUtils.isUnforwardable(messageObject))
                    && AyuMessageUtils.isMediaDownloadable(messageObject, false)) {
                result.add(messageObject);
            }
        }
        return result;
    }

    private boolean hasUndownloadedAyuDeletedMedia(ArrayList<MessageObject> messages) {
        for (int i = 0; i < messages.size(); i++) {
            MessageObject messageObject = messages.get(i);
            if (messageObject != null && messageObject.isAyuDeleted() && needsLocalCopy(messageObject) && !hasLocalCopy(messageObject)) {
                return true;
            }
        }
        return false;
    }

    private boolean needsLocalCopy(MessageObject messageObject) {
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

    private boolean hasLocalCopy(MessageObject messageObject) {
        return resolveExistingFile(messageObject) != null;
    }

    private String resolveMessageText(MessageObject messageObject) {
        CharSequence messageText = resolveMessageTextSequence(messageObject);
        return messageText != null ? messageText.toString() : "";
    }

    private CharSequence resolveMessageTextSequence(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return null;
        }
        if (messageObject.type == MessageObject.TYPE_EMOJIS
                || messageObject.type == MessageObject.TYPE_ANIMATED_STICKER
                || messageObject.type == MessageObject.TYPE_STICKER) {
            return null;
        }

        CharSequence messageText = ChatActivity.getMessageCaption(messageObject, null, null);
        if (messageText == null && messageObject.isPoll()) {
            try {
                TLRPC.TL_messageMediaPoll pollMedia = (TLRPC.TL_messageMediaPoll) messageObject.messageOwner.media;
                if (pollMedia != null && pollMedia.poll != null) {
                    StringBuilder pollText = new StringBuilder("Poll: ")
                            .append(pollMedia.poll.question.text)
                            .append('\n');
                    for (int i = 0; i < pollMedia.poll.answers.size(); i++) {
                        TLRPC.PollAnswer answer = pollMedia.poll.answers.get(i);
                        pollText.append("- ");
                        pollText.append(answer != null && answer.text != null ? answer.text.text : "");
                        pollText.append('\n');
                    }
                    messageText = pollText.toString();
                }
            } catch (Exception ignored) {
            }
        }
        if (messageText == null && MessageObject.isMediaEmpty(messageObject.messageOwner)) {
            messageText = ChatActivity.getMessageContent(messageObject, 0, false);
        }
        if (messageText != null && Emoji.fullyConsistsOfEmojis(messageText)) {
            messageText = null;
        }
        if (messageObject.translated || messageObject.isRestrictedMessage) {
            messageText = null;
        }
        return messageText;
    }

    /** Name for a converted video: the original file name with the extension forced to .mp4. */
    /** h:mm:ss for the job log's custom-cut messages. */
    private static String formatCutTime(long us) {
        if (us < 0) return "?";
        long s = us / 1_000_000L;
        return (s / 3600) + ":" + String.format("%02d:%02d", (s / 60) % 60, s % 60);
    }

    private static String compressedFileName(MessageObject messageObject, TLRPC.Document source) {
        String n = null;
        if (source != null && source.attributes != null) {
            for (TLRPC.DocumentAttribute a : source.attributes) {
                if (a instanceof TLRPC.TL_documentAttributeFilename && !TextUtils.isEmpty(a.file_name)) {
                    n = a.file_name;
                    break;
                }
            }
        }
        if (TextUtils.isEmpty(n) && messageObject != null) {
            try {
                String mn = messageObject.getFileName();
                if (!TextUtils.isEmpty(mn)) {
                    n = mn;
                }
            } catch (Throwable ignore) {
            }
        }
        if (TextUtils.isEmpty(n)) {
            return null;
        }
        int dot = n.lastIndexOf('.');
        return (dot > 0 ? n.substring(0, dot) : n) + ".mp4";
    }

    /** The account's server-side caption limit (1024, more for premium) as enforced by the UI. */
    private int maxCaptionLength() {
        return org.telegram.messenger.MessagesController.getInstance(currentAccount).maxCaptionLength;
    }

    private String getTextFallback(String sourceText, String caption) {
        if (!TextUtils.isEmpty(sourceText)) {
            return sourceText;
        }
        return caption;
    }

    private CaptionPayload resolveOriginalCaption(MessageObject messageObject, String sourceText) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return new CaptionPayload(null, new ArrayList<>());
        }

        String caption = null;
        if (messageObject.isPhoto()) {
            String photoCaption = resolvePhotoCaption(messageObject);
            caption = !TextUtils.isEmpty(photoCaption) ? photoCaption : sourceText;
        } else if (messageObject.getDocument() != null) {
            caption = sourceText;
        }

        return new CaptionPayload(caption, caption != null ? copyEntities(messageObject) : new ArrayList<>());
    }

    private String resolvePhotoCaption(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || !messageObject.isPhoto()) {
            return null;
        }
        TLRPC.Photo photo = MessageObject.getPhoto(messageObject.messageOwner);
        if (photo == null || TextUtils.isEmpty(photo.caption)) {
            return null;
        }
        return photo.caption;
    }

    private String resolvePath(MessageObject messageObject) {
        String path = AyuAttachments.getInstance(currentAccount).getExistingPath(messageObject, false);
        return TextUtils.isEmpty(path) || "/".equals(path) ? null : path;
    }

    private boolean sendTextSync(MessageObject messageObject, String sourceText, long targetDialogId, boolean notify, int scheduleDate, long payStars) {
        if (TextUtils.isEmpty(sourceText)) {
            return false;
        }

        ArrayList<TLRPC.MessageEntity> entities = copyEntitiesOrNull(messageObject);
        SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(
                sourceText,
                targetDialogId,
                replyToTopMessage,
                replyToTopMessage,
                null,
                false,
                entities,
                null,
                null,
                notify,
                scheduleDate,
                0,
                null,
                false
        );
        applySendContext(params, payStars);

        return AyuSequentialUtils.dispatchSendSync(currentAccount, targetDialogId, null, true, false, () -> dispatchForTransferOwner(() ->
                SendMessagesHelper.getInstance(currentAccount).sendMessage(params)), null, () -> !transferOwnerActive()) == AyuSequentialUtils.SEND_CONFIRMED;
    }

    private boolean sendStickerSync(MessageObject messageObject, long targetDialogId, boolean notify, int scheduleDate, long payStars) {
        if (messageObject == null || messageObject.getDocument() == null) {
            return false;
        }
        MessageObject replyToMessage = replyToTopMessage;
        SendMessageChatArguments.Builder stickerChatArguments = new SendMessageChatArguments.Builder();
        stickerChatArguments.setQuickReplyShortcut(quickReplyShortcut, quickReplyShortcutId);
        return AyuSequentialUtils.dispatchSendSync(currentAccount, targetDialogId, null, true, false, () -> dispatchForTransferOwner(() ->
                SendMessagesHelper.getInstance(currentAccount).sendSticker(
                        messageObject.getDocument(),
                        null,
                        targetDialogId,
                        replyToMessage,
                        replyToMessage,
                        null,
                        null,
                        null,
                        notify,
                        scheduleDate,
                        0,
                        false,
                        null,
                        stickerChatArguments.build(),
                        payStars,
                        monoForumPeerId,
                        suggestionParams
                )), null, () -> !transferOwnerActive()) == AyuSequentialUtils.SEND_CONFIRMED;
    }

    /** v4.62: receipt of the last confirmed send on this forward run (serial loop = race-free). */
    public volatile AyuSequentialUtils.SendReceipt lastReceipt;
    public volatile boolean lastReceiptForDispatch;
    public volatile com.radolyn.ayugram.transfer.AlbumStageEvidence albumStage;

    /** v4.77: one staged album part awaiting its own confirmation. */
    private static final class PendingDispatch {
        AyuSequentialUtils.PendingSend handle;
        AyuSequentialUtils.SendReceipt receipt;
        com.radolyn.ayugram.transfer.AlbumStageEvidence observed;
        String uploadPath;
        Runnable onConfirmed;
        boolean preResolved;
        int preResult;
    }

    /** v4.77: while an album group is staged, grouped dispatches collect here instead of
     *  blocking, so the whole group is sent before any per-part ack is awaited. */
    private ArrayList<PendingDispatch> groupDispatchCollector;
    /** v4.66: the last item's failure came with per-item flood evidence (its exact message
     *  id or upload path was rate-limit-rejected) - the only case the runner auto-retries. */
    public volatile boolean lastItemFloodRejected;

    private int dispatchParamsSync(SendMessagesHelper.SendMessageParams params, String uploadTrackingPath, long targetDialogId, long payStars, boolean waitForMessage, boolean waitForUpload) {
        return dispatchParamsAwait(dispatchParamsStart(params, uploadTrackingPath, targetDialogId, payStars, waitForMessage, waitForUpload));
    }

    private PendingDispatch dispatchParamsStart(SendMessagesHelper.SendMessageParams params, String uploadTrackingPath, long targetDialogId, long payStars, boolean waitForMessage, boolean waitForUpload) {
        if (params == null) {
            return null;
        }
        applySendContext(params, payStars);
        String effectiveUploadPath = !TextUtils.isEmpty(uploadTrackingPath) ? uploadTrackingPath : params.path;
        com.radolyn.ayugram.transfer.AlbumStageEvidence observed = null;
        if (transferOwner > 0 && params.params != null && params.params.containsKey("groupId")) {
            observed = new com.radolyn.ayugram.transfer.AlbumStageEvidence(currentAccount, transferOwner,
                    targetDialogId, params.replyToTopMsg != null ? params.replyToTopMsg.getId() : 0);
            params.albumStage = observed;
            albumStage = observed;
        }
        PendingDispatch pending = new PendingDispatch();
        pending.observed = observed;
        pending.uploadPath = effectiveUploadPath;
        pending.receipt = new AyuSequentialUtils.SendReceipt();
        pending.handle = AyuSequentialUtils.dispatchSendStart(currentAccount, targetDialogId, effectiveUploadPath, waitForMessage, waitForUpload && !TextUtils.isEmpty(effectiveUploadPath), () -> dispatchForTransferOwner(() ->
                SendMessagesHelper.getInstance(currentAccount).sendMessage(params)), pending.receipt, () -> stopRequested || disposed || !transferOwnerActive());
        // v4.77: only album-grouped dispatches collect for a deferred await; every other
        // send keeps its existing blocking dispatchSendSync behavior.
        if (groupDispatchCollector != null && params.params != null && params.params.containsKey("groupId")) {
            groupDispatchCollector.add(pending);
        }
        return pending;
    }

    private int dispatchParamsAwait(PendingDispatch pending) {
        return dispatchParamsAwaitMessage(pending, dispatchParamsAwaitUpload(pending));
    }

    /** v4.78: upload half of a staged send's wait. Album groups run this for every part first. */
    private int dispatchParamsAwaitUpload(PendingDispatch pending) {
        if (pending == null) {
            return AyuSequentialUtils.SEND_FAILED;
        }
        if (pending.preResolved) {
            return pending.preResult;
        }
        return AyuSequentialUtils.dispatchSendAwaitUpload(pending.handle);
    }

    /** v4.78: delivery half; runs only after this part's upload phase resolved. */
    private int dispatchParamsAwaitMessage(PendingDispatch pending, int uploadResult) {
        if (pending == null) {
            return AyuSequentialUtils.SEND_FAILED;
        }
        if (pending.preResolved) {
            return pending.preResult;
        }
        AyuSequentialUtils.SendReceipt receipt = pending.receipt;
        int res = AyuSequentialUtils.dispatchSendAwaitMessage(pending.handle, uploadResult);
        if (pending.observed != null) pending.observed.ended(receipt.uploadWaitExpired, receipt.deliveryWaitExpired);
        if (res == AyuSequentialUtils.SEND_CONFIRMED && !lastReceiptForDispatch) {
            lastReceipt = receipt;
            lastReceiptForDispatch = true;
        }
        // v4.66: per-item proof, not account-level timing: only THIS item's bound message id
        // or upload file being rate-limit-rejected counts (consumed once, serial loop).
        lastItemFloodRejected = res == AyuSequentialUtils.SEND_FAILED
                && com.radolyn.ayugram.transfer.FloodWaitTracker.consumeRejected(currentAccount, receipt.localId, pending.uploadPath);
        if (res == AyuSequentialUtils.SEND_CONFIRMED && pending.onConfirmed != null) {
            pending.onConfirmed.run();
        }
        return res;
    }

    private String resolvePhotoUploadTrackingPath(TLRPC.TL_photo photo) {
        if (photo == null || photo.sizes == null || photo.sizes.isEmpty()) {
            return null;
        }
        TLRPC.PhotoSize photoSize = photo.sizes.get(photo.sizes.size() - 1);
        if (photoSize == null || photoSize.location == null) {
            photoSize = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize(true));
        }
        if (photoSize == null || photoSize.location == null) {
            return null;
        }
        return FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE) + "/" + photoSize.location.volume_id + "_" + photoSize.location.local_id + ".jpg";
    }

    private File resolveExistingFile(MessageObject messageObject) {
        File ranged = rangeCutFiles.get(messageObject.getId());
        if (ranged != null && ranged.exists()) {
            return ranged;
        }
        String path = resolvePath(messageObject);
        if (TextUtils.isEmpty(path)) {
            return null;
        }
        File file = new File(path);
        return file.exists() && !file.isDirectory() ? file : null;
    }

    private ArrayList<TLRPC.MessageEntity> copyEntitiesOrNull(MessageObject messageObject) {
        ArrayList<TLRPC.MessageEntity> entities = copyEntities(messageObject);
        return entities.isEmpty() ? null : entities;
    }

    private HashMap<String, String> buildGroupedParams(Long groupToken, boolean finalItem) {
        return groupToken != null ? mapper.createGroupedParams(groupToken, finalItem) : null;
    }

    private SendMessagesHelper.SendMessageParams buildOriginalPhotoParams(TLRPC.Photo sourcePhoto, File file, String caption, ArrayList<TLRPC.MessageEntity> entities, long targetDialogId, boolean notify, int scheduleDate, Long groupToken, boolean finalItem, boolean hasMediaSpoilers, boolean invertMedia) {
        TLRPC.TL_photo photo = mapPhoto(sourcePhoto, file);
        if (photo == null) {
            return null;
        }
        HashMap<String, String> params = buildGroupedParams(groupToken, finalItem);
        if (params != null) {
            params.put("originalPath", resolvePhotoUploadTrackingPath(photo));
        }
        SendMessagesHelper.SendMessageParams sendParams = SendMessagesHelper.SendMessageParams.of(
                photo,
                file.getAbsolutePath(),
                targetDialogId,
                replyToTopMessage,
                replyToTopMessage,
                TextUtils.isEmpty(caption) ? null : caption,
                entities,
                null,
                params,
                notify,
                scheduleDate,
                0,
                0,
                null,
                false,
                hasMediaSpoilers
        );
        sendParams.invert_media = invertMedia;
        return sendParams;
    }

    private SendMessagesHelper.SendMessageParams buildOriginalDocumentParams(MessageObject messageObject, TLRPC.Document sourceDocument, File file, String caption, ArrayList<TLRPC.MessageEntity> entities, long targetDialogId, boolean notify, int scheduleDate, Long groupToken, boolean finalItem, boolean hasMediaSpoilers, boolean invertMedia) {
        return buildOriginalDocumentParams(messageObject, sourceDocument, file, caption, entities, targetDialogId, notify, scheduleDate, groupToken, finalItem, hasMediaSpoilers, invertMedia, null);
    }

    private SendMessagesHelper.SendMessageParams buildOriginalDocumentParams(MessageObject messageObject, TLRPC.Document sourceDocument, File file, String caption, ArrayList<TLRPC.MessageEntity> entities, long targetDialogId, boolean notify, int scheduleDate, Long groupToken, boolean finalItem, boolean hasMediaSpoilers, boolean invertMedia, String preferredFileName) {
        TLRPC.TL_document document = mapDocument(messageObject, sourceDocument, file, false);
        if (document == null) {
            return null;
        }
        applyFileName(document, file, preferredFileName);
        SendMessagesHelper.SendMessageParams sendParams = SendMessagesHelper.SendMessageParams.of(
                document,
                null,
                file.getAbsolutePath(),
                targetDialogId,
                replyToTopMessage,
                replyToTopMessage,
                TextUtils.isEmpty(caption) ? null : caption,
                entities,
                null,
                buildGroupedParams(groupToken, finalItem),
                notify,
                scheduleDate,
                0,
                0,
                null,
                null,
                false,
                hasMediaSpoilers
        );
        sendParams.invert_media = invertMedia;
        return sendParams;
    }

    private TLRPC.TL_document mapDocument(MessageObject messageObject, TLRPC.Document source, File file, boolean keepFileReference) {
        if (source == null) {
            return null;
        }
        int currentTime = AccountInstance.getInstance(currentAccount).getConnectionsManager().getCurrentTime();
        TLRPC.TL_document mapped = new TLRPC.TL_document();
        mapped.flags = source.flags;
        mapped.file_reference = keepFileReference && source.file_reference != null ? source.file_reference : new byte[0];
        mapped.dc_id = keepFileReference ? source.dc_id : Integer.MIN_VALUE;
        mapped.user_id = source.user_id;
        mapped.version = source.version;
        mapped.mime_type = source.mime_type;
        mapped.file_name = source.file_name;
        mapped.file_name_fixed = source.file_name_fixed;
        mapped.date = currentTime;
        if (file != null) {
            mapped.size = file.length();
            mapped.localPath = file.getAbsolutePath();
        }
        mapped.thumbs = source.thumbs;
        mapped.video_thumbs = source.video_thumbs;
        mapped.localThumbPath = source.localThumbPath;
        mapped.attributes = source.attributes != null ? new ArrayList<>(source.attributes) : new ArrayList<>();
        if (messageObject != null && messageObject.isGif()) {
            mapped.mime_type = "video/mp4";
        }
        return mapped;
    }

    /** Guarantees a real file name on the sent document: an explicit preferred name wins
     * (split parts: "<name>_partIofN.mp4"; converted: original base name + ".mp4"), then the
     * source's own filename attribute, then the local file's name. */
    private static void applyFileName(TLRPC.TL_document doc, File f, String preferred) {
        if (doc == null) {
            return;
        }
        String name = preferred;
        if (TextUtils.isEmpty(name) && doc.attributes != null) {
            for (TLRPC.DocumentAttribute a : doc.attributes) {
                if (a instanceof TLRPC.TL_documentAttributeFilename && !TextUtils.isEmpty(a.file_name)) {
                    name = a.file_name;
                    break;
                }
            }
        }
        if (TextUtils.isEmpty(name) && f != null) {
            name = f.getName();
        }
        if (TextUtils.isEmpty(name)) {
            return;
        }
        if (doc.attributes == null) {
            doc.attributes = new ArrayList<>();
        }
        for (TLRPC.DocumentAttribute a : doc.attributes) {
            if (a instanceof TLRPC.TL_documentAttributeFilename) {
                a.file_name = name;
                return;
            }
        }
        TLRPC.TL_documentAttributeFilename fn = new TLRPC.TL_documentAttributeFilename();
        fn.file_name = name;
        doc.attributes.add(fn);
    }

    private TLRPC.TL_photo mapPhoto(TLRPC.Photo source, File file) {
        if (source == null || file == null) {
            return null;
        }
        int currentTime = AccountInstance.getInstance(currentAccount).getConnectionsManager().getCurrentTime();
        TLRPC.TL_photo mapped = SendMessagesHelper.getInstance(currentAccount).generatePhotoSizes(file.getAbsolutePath(), null);
        if (mapped == null) {
            return null;
        }
        mapped.flags = source.flags;
        mapped.has_stickers = source.has_stickers;
        mapped.date = currentTime;
        mapped.geo = source.geo;
        mapped.caption = source.caption;
        return mapped;
    }

    private SendMessagesHelper.SendMessageParams buildMappedPhotoParams(MessageObject messageObject, String caption, ArrayList<TLRPC.MessageEntity> entities, long targetDialogId, boolean notify, int scheduleDate, HashMap<String, String> extraParams, boolean allowPseudoReply, boolean invertMedia) {
        String filePath = resolvePath(messageObject);
        TLRPC.TL_photo photo = mapper.mapPhoto(messageObject, filePath);
        if (photo == null) {
            return null;
        }
        ArrayList<TLRPC.MessageEntity> effectiveEntities = cloneEntities(entities);
        String effectiveCaption = allowPseudoReply ? prependPseudoReplyCaption(messageObject, caption, effectiveEntities, true) : caption;
        if (TextUtils.isEmpty(effectiveCaption)) {
            effectiveCaption = null;
        }
        HashMap<String, String> params = extraParams != null ? new HashMap<>(extraParams) : null;
        SendMessagesHelper.SendMessageParams sendParams = SendMessagesHelper.SendMessageParams.of(
                photo,
                filePath,
                targetDialogId,
                null,
                null,
                effectiveCaption,
                effectiveEntities.isEmpty() ? null : effectiveEntities,
                null,
                params,
                notify,
                scheduleDate,
                0,
                mapper.getMessageTtl(messageObject),
                messageObject,
                false,
                messageObject != null && messageObject.hasMediaSpoilers()
        );
        sendParams.invert_media = invertMedia;
        return sendParams;
    }

    private SendMessagesHelper.SendMessageParams buildMappedDocumentParams(MessageObject messageObject, String caption, ArrayList<TLRPC.MessageEntity> entities, long targetDialogId, boolean notify, int scheduleDate, HashMap<String, String> extraParams, boolean allowPseudoReply, boolean invertMedia) {
        String filePath = resolvePath(messageObject);
        if (TextUtils.isEmpty(filePath)) {
            return null;
        }
        TLRPC.TL_document document = mapper.mapDocument(messageObject, filePath);
        if (document == null) {
            return null;
        }
        ArrayList<TLRPC.MessageEntity> effectiveEntities = cloneEntities(entities);
        String effectiveCaption = allowPseudoReply ? prependPseudoReplyCaption(messageObject, caption, effectiveEntities, false) : caption;
        if (TextUtils.isEmpty(effectiveCaption)) {
            effectiveCaption = null;
        }
        HashMap<String, String> params = extraParams != null ? new HashMap<>(extraParams) : null;
        SendMessagesHelper.SendMessageParams sendParams = SendMessagesHelper.SendMessageParams.of(
                document,
                null,
                filePath,
                targetDialogId,
                null,
                null,
                effectiveCaption,
                effectiveEntities.isEmpty() ? null : effectiveEntities,
                null,
                params,
                notify,
                scheduleDate,
                0,
                mapper.getMessageTtl(messageObject),
                messageObject,
                null,
                false,
                messageObject != null && messageObject.hasMediaSpoilers()
        );
        sendParams.invert_media = invertMedia;
        return sendParams;
    }

    private SendMessagesHelper.SendMessageParams buildDocumentFallbackParams(MessageObject messageObject, String caption, ArrayList<TLRPC.MessageEntity> entities, long targetDialogId, boolean notify, int scheduleDate, HashMap<String, String> extraParams, boolean allowPseudoReply, boolean invertMedia) {
        String filePath = resolvePath(messageObject);
        if (TextUtils.isEmpty(filePath)) {
            return null;
        }

        File file = new File(filePath);
        if (!file.exists()) {
            return null;
        }

        TLRPC.TL_document document = mapper.mapDocument(messageObject, filePath);
        if (document == null) {
            return null;
        }

        document.localPath = filePath;
        document.size = (int) file.length();
        document.date = (int) (System.currentTimeMillis() / 1000);

        ArrayList<TLRPC.MessageEntity> effectiveEntities = cloneEntities(entities);
        String effectiveCaption = allowPseudoReply ? prependPseudoReplyCaption(messageObject, caption, effectiveEntities, false) : caption;
        if (TextUtils.isEmpty(effectiveCaption)) {
            effectiveCaption = null;
        }

        HashMap<String, String> params = extraParams != null ? new HashMap<>(extraParams) : null;
        SendMessagesHelper.SendMessageParams sendParams = SendMessagesHelper.SendMessageParams.of(
                document,
                null,
                filePath,
                targetDialogId,
                null,
                null,
                effectiveCaption,
                effectiveEntities.isEmpty() ? null : effectiveEntities,
                null,
                params,
                notify,
                scheduleDate,
                0,
                0,
                messageObject,
                null,
                false,
                messageObject != null && messageObject.hasMediaSpoilers()
        );
        sendParams.invert_media = invertMedia;
        return sendParams;
    }

    private ArrayList<TLRPC.MessageEntity> copyEntities(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || messageObject.messageOwner.entities == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(messageObject.messageOwner.entities);
    }

    private ArrayList<TLRPC.MessageEntity> cloneEntities(ArrayList<TLRPC.MessageEntity> entities) {
        return entities == null ? new ArrayList<>() : new ArrayList<>(entities);
    }

    private void applySendContext(SendMessagesHelper.SendMessageParams params, long payStars) {
        if (params == null) {
            return;
        }
        if (params.replyToMsg == null) {
            params.replyToMsg = replyToTopMessage;
        }
        if (params.replyToTopMsg == null) {
            params.replyToTopMsg = replyToTopMessage;
        }
        SendMessageChatArguments.Builder builder = new SendMessageChatArguments.Builder();
        builder.setQuickReplyShortcut(quickReplyShortcut, quickReplyShortcutId);
        params.sendMessageChatArguments = builder.build();
        params.quick_reply_shortcut = quickReplyShortcut;
        params.quick_reply_shortcut_id = quickReplyShortcutId;
        params.payStars = payStars;
        params.monoForumPeer = monoForumPeerId;
        params.suggestionParams = suggestionParams;
    }

    private String prependPseudoReply(MessageObject messageObject, String text, ArrayList<TLRPC.MessageEntity> entities) {
        return AyuMessageUtils.prependPseudoReply(text, null, null, targetDialogId, null, messageObject, entities).text;
    }

    private String prependPseudoReplyCaption(MessageObject messageObject, String caption, ArrayList<TLRPC.MessageEntity> entities, boolean photoMarker) {
        return AyuMessageUtils.prependPseudoReply(null, caption, photoMarker ? new TLRPC.TL_photo() : null, targetDialogId, null, messageObject, entities).caption;
    }

    private boolean ensureTaskCanProceed(long taskId, CompletionCallback onComplete) {
        if (disposed || !isTaskActive(taskId) || stopRequested || !transferOwnerActive()) {
            finishRun(taskId, false, onComplete);
            return false;
        }
        return true;
    }

    private synchronized long startRun(int messageCount, long targetDialogId, int chunkIndex, int chunkCount) {
        activeTaskId++;
        this.targetDialogId = targetDialogId;
        this.currentChunkIndex = Math.max(chunkIndex, 0);
        this.totalChunks = Math.max(chunkCount, 1);
        this.currentStatus = STATUS_LOADING;
        this.totalMessages = Math.max(messageCount, 0);
        this.sentMessages = 0;
        this.skippedMessages = 0;
        this.currentStatusDetail = LocaleController.getString(R.string.ForceForwardStatusPreparingMedia);
        this.lastFailureReason = null;
        this.stopRequested = false;
        this.statusUpdateVersion = 0;
        activeForwards.put(targetDialogId, this);
        notifyStatusChanged();
        return activeTaskId;
    }

    private synchronized boolean isTaskActive(long taskId) {
        return activeTaskId == taskId;
    }

    private void updateLoadingState(String detail) {
        currentStatus = STATUS_LOADING;
        currentStatusDetail = detail;
        notifyStatusChanged();
    }

    private void updateForwardingState(String detail) {
        currentStatus = STATUS_FORWARDING;
        currentStatusDetail = detail;
        notifyStatusChanged();
    }

    private synchronized void setFailureReason(String failureReason) {
        lastFailureReason = failureReason;
    }

    private void failRun(long taskId, String failureReason, CompletionCallback onComplete) {
        setFailureReason(failureReason);
        finishRun(taskId, false, onComplete);
    }

    private void onMessageSent() {
        sentMessages++;
        notifyStatusChanged();
    }

    private void onMessageSkipped() {
        if (totalMessages > 0) {
            totalMessages--;
        }
        skippedMessages++;
        if (sentMessages > totalMessages) {
            sentMessages = totalMessages;
        }
        notifyStatusChanged();
    }

    private void finishRun(long taskId, boolean shouldContinue, CompletionCallback onComplete) {
        boolean currentTask;
        synchronized (this) {
            currentTask = activeTaskId == taskId;
            if (currentTask) {
                if (skippedMessages > 0 && shouldContinue && lastFailureReason == null) {
                    lastFailureReason = LocaleController.formatString(R.string.ForceForwardSomeSkipped, skippedMessages);
                }
                clearRunStateLocked();
            }
        }

        if (currentTask) {
            notifyStatusChanged();
        }

        final boolean callbackResult = currentTask && shouldContinue;
        AndroidUtilities.runOnUIThread(() -> {
            if (detached) {
                if (currentTask) {
                    disposed = true;
                }
                return;
            }
            if (onComplete != null) {
                onComplete.onComplete(callbackResult);
            }
        });
    }

    private void clearRunStateLocked() {
        if (targetDialogId != 0L) {
            activeForwards.remove(targetDialogId);
        }
        activeTaskId = 0L;
        targetDialogId = 0L;
        currentStatus = STATUS_IDLE;
        totalMessages = 0;
        sentMessages = 0;
        skippedMessages = 0;
        currentStatusDetail = null;
        stopRequested = false;
        currentChunkIndex = 0;
        totalChunks = 1;
        statusUpdateVersion = 0;
    }

    private void notifyStatusChanged() {
        if (disposed) {
            return;
        }
        int updateMask = STATUS_REFRESH_MASK_BASE | ((statusUpdateVersion++ & 0x1FF) << 21);
        AndroidUtilities.runOnUIThread(() ->
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, updateMask));
    }

    private void runCompletion(CompletionCallback onComplete, boolean shouldContinue) {
        AndroidUtilities.runOnUIThread(() -> {
            if (onComplete != null) {
                onComplete.onComplete(shouldContinue);
            }
        });
    }
}
