package com.radolyn.ayugram.transfer;

/** Pure report rules. Neither aggregate counts nor similarity can prove delivery. */
public final class BulkReconcileEvidence {
    public enum State { PRESENT, NOT_SENT_BY_RUN, UNVERIFIED }
    private BulkReconcileEvidence() {}

    public static State classify(boolean exactTargetVerified, boolean explicitlyNotDispatched, boolean attempted) {
        if (exactTargetVerified) return State.PRESENT;
        if (explicitlyNotDispatched && !attempted) return State.NOT_SENT_BY_RUN;
        return State.UNVERIFIED;
    }

    public static boolean matchesTarget(long expectedOwner, long activeOwner, int expectedType, int actualType,
                                        long expectedDialog, long actualDialog, int expectedTopic, int actualTopic,
                                        int expectedId, int actualId) {
        return TransferPeerBinding.ownerMatches(expectedOwner, activeOwner)
                && TransferPeerBinding.matches(expectedType, expectedDialog, actualType, actualDialog)
                && expectedTopic == actualTopic && expectedId > 0 && expectedId == actualId;
    }
}
