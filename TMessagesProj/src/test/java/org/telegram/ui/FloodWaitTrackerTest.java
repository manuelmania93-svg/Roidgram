package org.telegram.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.radolyn.ayugram.transfer.FloodWaitTracker;

import org.junit.Test;

/**
 * v4.66 QA fixtures: the auto-retry after a rate limit must be justified by evidence
 * for the EXACT item, never by account-level timing. sendResult mirrors
 * AyuSequentialUtils: 1 confirmed, 0 uncertain, -1 failed.
 */
public class FloodWaitTrackerTest {

    @Test
    public void unrelatedAccountFloodDoesNotRequeueGenericFailure() {
        FloodWaitTracker.resetForTests();
        // Some OTHER message on the account was flood-rejected: the timer is active.
        FloodWaitTracker.noteRejectedMessage(0, 555, "FLOOD_WAIT_60");
        assertTrue(FloodWaitTracker.isActive(0));
        // Item 777 now fails generically (corrupt file, expired reference, ...).
        assertFalse(FloodWaitTracker.consumeRejected(0, 777, "/tmp/x.mp4"));
        assertFalse(FloodWaitTracker.shouldRequeueAfterFlood(-1, false));
    }

    @Test
    public void explicitPerItemFloodRejectionRequeues() {
        FloodWaitTracker.resetForTests();
        FloodWaitTracker.noteRejectedMessage(0, 777, "FLOOD_WAIT_60");
        boolean evidence = FloodWaitTracker.consumeRejected(0, 777, null);
        assertTrue(evidence);
        assertTrue(FloodWaitTracker.shouldRequeueAfterFlood(-1, evidence));
    }

    @Test
    public void uploadPathEvidenceRequeues() {
        FloodWaitTracker.resetForTests();
        FloodWaitTracker.noteRejectedPath(0, "/tmp/a.mp4", "FLOOD_WAIT_30");
        assertTrue(FloodWaitTracker.consumeRejected(0, 0, "/tmp/a.mp4"));
    }

    @Test
    public void evidenceIsConsumedOnce() {
        FloodWaitTracker.resetForTests();
        FloodWaitTracker.noteRejectedMessage(0, 777, "FLOOD_WAIT_60");
        assertTrue(FloodWaitTracker.consumeRejected(0, 777, null));
        // A stale rejection must never justify retrying a later, different failure.
        assertFalse(FloodWaitTracker.consumeRejected(0, 777, null));
    }

    @Test
    public void lostAckUncertainIsNeverAutoRetried() {
        FloodWaitTracker.resetForTests();
        FloodWaitTracker.noteRejectedMessage(0, 777, "FLOOD_WAIT_60");
        // Timeout outcome: even with evidence present, uncertain stays stopped.
        assertFalse(FloodWaitTracker.shouldRequeueAfterFlood(0, true));
    }

    @Test
    public void confirmedIsNeverRequeued() {
        assertFalse(FloodWaitTracker.shouldRequeueAfterFlood(1, true));
        assertFalse(FloodWaitTracker.shouldRequeueAfterFlood(1, false));
    }

    @Test
    public void nonFloodErrorLeavesNoEvidence() {
        FloodWaitTracker.resetForTests();
        FloodWaitTracker.noteRejectedMessage(0, 777, "FILE_REFERENCE_4_EXPIRED");
        assertFalse(FloodWaitTracker.isActive(0));
        assertFalse(FloodWaitTracker.consumeRejected(0, 777, null));
    }

    @Test
    public void parseSecondsReadsBothPrefixes() {
        assertEquals(60, FloodWaitTracker.parseSeconds("FLOOD_WAIT_60"));
        assertEquals(7, FloodWaitTracker.parseSeconds("SLOWMODE_WAIT_7"));
        assertEquals(-1, FloodWaitTracker.parseSeconds("FILE_REFERENCE_4_EXPIRED"));
        assertEquals(-1, FloodWaitTracker.parseSeconds(null));
    }
}
