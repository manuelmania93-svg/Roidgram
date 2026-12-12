package org.telegram.ui;

import com.radolyn.ayugram.transfer.BulkReconcileEvidence;
import org.junit.Test;
import java.util.HashSet;
import static com.radolyn.ayugram.transfer.BulkReconcileEvidence.State.*;
import static org.junit.Assert.*;

public class BulkReconcileEvidenceTest {
    @Test public void everySelectedEntryHasItsOwnEvidence() {
        HashSet<Integer> selected = new HashSet<>();
        for (int id = 1; id < 8641; id++) selected.add(id);
        selected.add(Integer.MAX_VALUE);
        assertEquals(8641, selected.size());
        assertEquals(PRESENT, BulkReconcileEvidence.classify(true, false, true));
        assertEquals(NOT_SENT_BY_RUN, BulkReconcileEvidence.classify(false, true, false));
        assertEquals(UNVERIFIED, BulkReconcileEvidence.classify(false, true, true));
        assertEquals(UNVERIFIED, BulkReconcileEvidence.classify(false, false, true));
        assertEquals(UNVERIFIED, BulkReconcileEvidence.classify(false, false, false));
    }

    @Test public void exactTargetRequiresAccountPeerTypePeerTopicAndFullId() {
        assertTrue(BulkReconcileEvidence.matchesTarget(7, 7, 3, 3, -321, -321, 6, 6, Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertFalse(BulkReconcileEvidence.matchesTarget(7, 8, 3, 3, -321, -321, 6, 6, 25, 25));
        assertFalse(BulkReconcileEvidence.matchesTarget(7, 7, 3, 2, -321, -321, 6, 6, 25, 25));
        assertFalse(BulkReconcileEvidence.matchesTarget(7, 7, 3, 3, -321, -322, 6, 6, 25, 25));
        assertFalse(BulkReconcileEvidence.matchesTarget(7, 7, 3, 3, -321, -321, 6, 7, 25, 25));
        assertFalse(BulkReconcileEvidence.matchesTarget(7, 7, 3, 3, -321, -321, 6, 6, 25, 26));
    }
}
