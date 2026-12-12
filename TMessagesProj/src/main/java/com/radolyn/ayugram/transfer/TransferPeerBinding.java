package com.radolyn.ayugram.transfer;

/** Telegram's app dialog IDs are signed native IDs, not Bot API IDs. */
public final class TransferPeerBinding {
    public static final int UNKNOWN = 0, USER = 1, GROUP = 2, CHANNEL = 3;

    private TransferPeerBinding() {}

    public static boolean ownerMatches(long savedOwner, long activeOwner) {
        return savedOwner > 0 && savedOwner == activeOwner;
    }

    public static int resolve(int savedKind, int observedKind, long dialogId, long channelHash) {
        if (savedKind != UNKNOWN && savedKind != observedKind) return UNKNOWN;
        if (observedKind == USER && dialogId > 0) return USER;
        if (observedKind == GROUP && dialogId < 0) return GROUP;
        if (observedKind == CHANNEL && dialogId < 0 && channelHash != 0) return CHANNEL;
        return UNKNOWN;
    }

    public static boolean acceptResult(java.util.Set<Integer> requested, java.util.Set<Integer> seen,
                                       int messageId, boolean empty, int kind, long dialogId,
                                       int rawKind, long rawDialogId) {
        return requested.contains(messageId) && seen.add(messageId)
                && ((empty && rawDialogId == 0) || matches(kind, dialogId, rawKind, rawDialogId));
    }

    public static boolean matches(int kind, long dialogId, int rawKind, long rawDialogId) {
        return kind != UNKNOWN && kind == rawKind && dialogId == rawDialogId;
    }
}
