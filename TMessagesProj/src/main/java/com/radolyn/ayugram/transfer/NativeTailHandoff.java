package com.radolyn.ayugram.transfer;

/** An idle handoff is only for a new native batch following a verified clean completion. */
public final class NativeTailHandoff {
    private NativeTailHandoff() {}

    public static boolean eligible(boolean idle, boolean sameCleanRun, boolean nativeJob,
                                   boolean originalAccount, boolean knownPermitted,
                                   boolean pristinePending, boolean blocked, boolean olderPending) {
        return idle && sameCleanRun && nativeJob && originalAccount && knownPermitted
                && pristinePending && !blocked && !olderPending;
    }
}
