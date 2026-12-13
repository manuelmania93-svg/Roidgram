package org.telegram.ui;

import com.radolyn.ayugram.transfer.BulkForwardWaitEvidence;
import org.junit.Test;
import static org.junit.Assert.*;

public class BulkForwardWaitEvidenceTest {
    @Test public void exactServerWaitsAreRecorded() {
        assertTrue(BulkForwardWaitEvidence.event(true, true, "FLOOD_WAIT_90", 2501, 10, 1000)
                .contains("FLOOD_WAIT | 90 s | batch starts at selection item 2501 (10 requested)"));
        assertTrue(BulkForwardWaitEvidence.event(true, true, "SLOWMODE_WAIT_2", 1, 1, 1000).contains("SLOWMODE_WAIT | 2 s"));
    }

    @Test public void protectedUnknownAndUnauditedRoutesAreExcluded() {
        assertNull(BulkForwardWaitEvidence.event(false, true, "FLOOD_WAIT_10", 1, 1, 1000));
        assertNull(BulkForwardWaitEvidence.event(true, false, "FLOOD_WAIT_10", 1, 1, 1000));
        assertNull(BulkForwardWaitEvidence.event(true, true, "FLOOD_WAIT_10", 0, 1, 1000));
    }

    @Test public void timeoutMalformedAndRawTextNeverBecomeWaitEvidence() {
        for (String value : new String[]{null, "TIMEOUT", "CHAT_FORWARDS_RESTRICTED", "FLOOD_WAIT_0",
                "FLOOD_WAIT_12 ignored", "SLOWMODE_WAIT_-11", "FLOOD_WAIT_99999999999"}) {
            assertNull(BulkForwardWaitEvidence.event(true, true, value, 1, 1, 1000));
        }
        assertTrue(BulkForwardWaitEvidence.NONE.contains("does not rule out throttling"));
    }
}
