package org.telegram.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.radolyn.ayugram.transfer.LockedTransferJob;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class LockedTransferJobTest {
    private LockedTransferJob job(int n) {
        LockedTransferJob j = new LockedTransferJob();
        Integer[] a = new Integer[n];
        for (int i = 0; i < n; i++) a[i] = 100 + i;
        j.setIds(Arrays.asList(a));
        return j;
    }

    @Test
    public void ackWithoutDestinationHoldsWithoutRequeue() {
        LockedTransferJob j = job(3);
        j.markInflight(100);
        assertTrue(j.applyDeliveryEvidence(100, 987, 1));
        j.markInflight(101);
        assertFalse(j.applyDeliveryEvidence(101, 0, 2));
        assertEquals(LockedTransferJob.SENT, j.states[0]);
        assertEquals(LockedTransferJob.UNCERTAIN, j.states[1]);
        assertEquals(LockedTransferJob.PENDING, j.states[2]);
        assertEquals(1, j.verifiedDeliveryCount());
        assertFalse(j.sentReceipts.containsKey(101));
        assertTrue(j.deliveryHold);
        assertEquals(LockedTransferJob.DELIVERY_UNCONFIRMED, j.lastError);
        assertEquals(0, j.requeue(LockedTransferJob.FAILED));
        assertEquals(0, j.requeue(LockedTransferJob.UNCERTAIN));
        assertFalse(j.applyDeliveryEvidence(101, 988, 3));
        assertTrue(j.deliveryHold);
    }

    @Test
    public void explicitVerificationReleasesDeliveryHoldWithoutBlindResend() {
        LockedTransferJob j = job(3);
        j.markInflight(100);
        j.settleInflight();
        j.holdUnconfirmedDelivery();

        assertEquals(1, j.requeueForVerify());
        assertFalse(j.deliveryHold);
        assertNull(j.lastError);
        assertEquals(LockedTransferJob.PENDING, j.states[0]);
        assertTrue(j.verifyIds.contains(100));
        assertEquals(0, j.requeue(LockedTransferJob.FAILED));
        assertFalse(j.applyDeliveryEvidence(100, 988, 3));
        assertEquals(LockedTransferJob.PENDING, j.states[0]);
        assertEquals(0, j.count(LockedTransferJob.SENT));
    }

    @Test
    public void albumConfirmationFallsBackToMatchingReceipt() {
        assertEquals(987, LockedTransferJob.resolveDeliveryServerId(false, 0, 987, true));
        assertEquals(654, LockedTransferJob.resolveDeliveryServerId(false, 654, 987, true));
        assertEquals(0, LockedTransferJob.resolveDeliveryServerId(false, 0, 987, false));
        assertEquals(0, LockedTransferJob.resolveDeliveryServerId(true, 654, 987, true));
    }

    @Test
    public void legacyAckAndMissingReceiptAreHeldWithoutLosingProvenReceipt() {
        LockedTransferJob j = job(4);
        for (int id : j.ids) j.markInflight(id);
        assertTrue(j.applyDeliveryEvidence(100, 987, 1));
        j.markDone(101, true);
        j.sentReceipts.put(101, "acked 14:07:48");
        j.markDone(102, true);
        assertTrue(j.holdLegacyUnverifiedDeliveries());
        assertFalse(j.holdLegacyUnverifiedDeliveries());
        assertEquals(1, j.verifiedDeliveryCount());
        assertEquals(2, j.count(LockedTransferJob.UNCERTAIN));
        assertTrue(j.deliveryHold);
        assertEquals("acked 14:07:48", j.sentReceipts.get(101));
    }

    @Test
    public void inflightBecomesUncertainNotPending() {
        LockedTransferJob j = job(4);
        j.markInflight(100);
        j.markDone(100, true);
        j.markInflight(101);
        assertEquals(1, j.settleInflight());
        assertEquals(LockedTransferJob.UNCERTAIN, j.states[1]);
        assertEquals(2, j.count(LockedTransferJob.PENDING));
        assertEquals(1, j.nextPendingIndex(0) == 2 ? 1 : 0);
        assertTrue(j.isUnfinished());
    }

    @Test
    public void uncertainIsNeverRequeuedByRetryFailed() {
        LockedTransferJob j = job(3);
        j.markInflight(100); j.markDone(100, false);
        j.markInflight(101); j.settleInflight();
        assertEquals(1, j.requeue(LockedTransferJob.FAILED));
        assertEquals(LockedTransferJob.UNCERTAIN, j.states[1]);
        assertEquals(1, j.requeue(LockedTransferJob.UNCERTAIN));
        assertEquals(LockedTransferJob.PENDING, j.states[1]);
    }

    @Test
    public void finishedJobIsNotUnfinished() {
        LockedTransferJob j = job(2);
        for (int i = 0; i < 2; i++) { j.markInflight(100 + i); j.markDone(100 + i, true); }
        assertFalse(j.isUnfinished());
        assertEquals(-1, j.nextPendingIndex(0));
    }

    @Test
    public void doneOnlyAppliesToInflight() {
        LockedTransferJob j = job(2);
        j.markDone(100, true);
        assertEquals(LockedTransferJob.PENDING, j.states[0]);
    }

    @Test
    public void batchIsOneMessageOrOneAlbum() {
        LockedTransferJob j = job(6);
        long[] g = {0, 7, 7, 7, 0, 9};
        List<Integer> b = j.nextBatch(g, 10);
        assertEquals(Arrays.asList(0), b);
        j.markInflight(100); j.markDone(100, true);
        assertEquals(Arrays.asList(1, 2, 3), j.nextBatch(g, 10));
        assertEquals(Arrays.asList(1, 2), j.nextBatch(g, 2));
    }

    // v4.67: duplicate protection + missing honesty.

    @Test
    public void requeueForVerifyFlagsUncertainOnly() {
        LockedTransferJob j = job(3);
        j.markInflight(100); j.markDone(100, true);   // SENT: untouched
        j.markInflight(101); j.settleInflight();      // UNCERTAIN
        // 102 stays PENDING
        assertEquals(1, j.requeueForVerify());
        assertEquals(LockedTransferJob.SENT, j.states[0]);
        assertEquals(LockedTransferJob.PENDING, j.states[1]);
        assertTrue(j.verifyIds.contains(101));
        assertFalse(j.verifyIds.contains(100));
        assertFalse(j.verifyIds.contains(102));
    }

    @Test
    public void adoptVerifiedMarksSentWithReceiptAndClearsFlag() {
        LockedTransferJob j = job(2);
        j.markInflight(100); j.settleInflight();
        j.requeueForVerify();
        j.adoptVerified(100, 424242, "(verified in target)");
        assertEquals(LockedTransferJob.SENT, j.states[0]);
        assertFalse(j.verifyIds.contains(100));
        String receipt = j.sentReceipts.get(100);
        assertTrue(receipt != null && receipt.contains("#424242") && receipt.contains("(verified in target)"));
    }

    @Test
    public void adoptVerifiedDoesNotTouchNonPending() {
        LockedTransferJob j = job(2);
        j.markInflight(100); j.markDone(100, true);
        j.adoptVerified(100, 1, "x");
        assertEquals(LockedTransferJob.SENT, j.states[0]);
        assertFalse(j.sentReceipts.containsKey(100)); // no fake receipt on an already-sent item
    }

    @Test
    public void noteAttemptKeepsTheFirstTimestamp() throws Exception {
        LockedTransferJob j = job(1);
        j.noteAttempt(100);
        long first = j.firstAttemptAt.get(100);
        Thread.sleep(5);
        j.noteAttempt(100);
        assertEquals(first, (long) j.firstAttemptAt.get(100));
    }
}
