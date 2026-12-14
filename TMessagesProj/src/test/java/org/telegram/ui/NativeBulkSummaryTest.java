package org.telegram.ui;

import com.radolyn.ayugram.transfer.NativeBulkSummary;
import org.junit.Test;
import static org.junit.Assert.*;

public class NativeBulkSummaryTest {
    @Test public void queuedIsNotAReceipt() {
        String text = NativeBulkSummary.describe(100, 0, 0, 100);
        assertTrue(text.contains("Queued: 100"));
        assertTrue(text.contains("do not verify delivery"));
        assertFalse(text.contains("Reported forwarded"));
    }

    @Test public void shortfallHasNoInventedCause() {
        String text = NativeBulkSummary.describe(100, 20, 5, 70);
        assertTrue(text.contains("No outcome recorded in this summary: 5"));
        assertTrue(text.contains("Filtered: 5"));
        assertFalse(text.contains("deleted"));
        assertFalse(text.contains("blocked"));
    }
}
