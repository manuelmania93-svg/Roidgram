package org.telegram.ui;

import com.radolyn.ayugram.transfer.AlbumStageEvidence;
import org.junit.Test;
import static org.junit.Assert.*;

public class AlbumStageEvidenceTest {
    @Test public void uploadCompleteCanWaitWithoutDispatchOrReceipt() {
        AlbumStageEvidence e = new AlbumStageEvidence(0, 42, -321, 9);
        assertTrue(e.staged(0, 42, -321, 9));
        e.uploaded(0, 42);
        e.ended(false, true);
        assertTrue(e.summary().contains("(wait ended)"));
        assertTrue(e.summary().contains("confirmation wait ended without completion"));
        assertTrue(e.summary().contains("file upload complete observed"));
        assertTrue(e.summary().contains("final send requested not observed"));
        assertTrue(e.summary().contains("delivery confirmed not observed"));
    }

    @Test public void onlyMatchingPositiveReceiptAfterDispatchConfirms() {
        AlbumStageEvidence e = new AlbumStageEvidence(0, 42, -321, 9);
        assertFalse(e.staged(1, 42, -321, 9));
        assertFalse(e.staged(0, 42, -321, 8));
        assertTrue(e.staged(0, 42, -321, 9));
        e.confirmed(0, 42, -321, 9, 51);
        e.requested(0, 41);
        assertTrue(e.summary().contains("final send requested not observed"));
        e.requested(0, 42);
        e.confirmed(0, 42, -321, 9, 0);
        e.confirmed(1, 42, -321, 9, 51);
        e.confirmed(0, 41, -321, 9, 51);
        e.confirmed(0, 42, -322, 9, 51);
        e.confirmed(0, 42, -321, 8, 51);
        assertTrue(e.summary().contains("delivery confirmed not observed"));
        e.confirmed(0, 42, -321, 9, 51);
        assertTrue(e.summary().contains("delivery confirmed observed"));
        assertTrue(e.summary().contains("file upload complete not observed"));
    }

    @Test public void newAttemptDoesNotInheritStages() {
        AlbumStageEvidence a = new AlbumStageEvidence(0, 42, 42, 0);
        AlbumStageEvidence b = new AlbumStageEvidence(0, 42, 42, 0);
        assertTrue(a.staged(0, 42, 42, 0));
        a.requested(0, 42);
        assertTrue(b.summary().contains("staged not observed"));
        assertTrue(b.summary().contains("final send requested not observed"));
    }
}
