package org.telegram.ui;

import com.radolyn.ayugram.transfer.LocalFileEvidence;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import static com.radolyn.ayugram.transfer.LocalFileEvidence.State.*;
import static org.junit.Assert.*;

public class LocalFileEvidenceTest {
    @Test public void labelsDescribeLocalAvailabilityOnly() {
        // Content-level binding would be the only "found"; nothing else is more than possible.
        assertEquals(LOCAL_COPY_FOUND, LocalFileEvidence.classify(true, true, true));
        assertEquals(POSSIBLE_LOCAL_MATCH, LocalFileEvidence.classify(false, true, true));
        assertEquals(NO_MATCH_IN_SELECTED, LocalFileEvidence.classify(false, true, false));
        assertEquals(NOT_CHECKED, LocalFileEvidence.classify(false, false, false));
        assertEquals(NOT_CHECKED, LocalFileEvidence.classify(false, false, true));
        // Even a content-level match without comparable metadata cannot be presented per item.
        assertEquals(NOT_CHECKED, LocalFileEvidence.classify(true, false, true));
        // A name match is never promoted to found on its own.
        assertNotEquals(LOCAL_COPY_FOUND, LocalFileEvidence.classify(false, true, true));
    }

    @Test public void exactNameAndSizeCandidateWins() {
        ArrayList<LocalFileEvidence.SelectedFile> files = new ArrayList<>(Arrays.asList(
                new LocalFileEvidence.SelectedFile("video.mp4", 10),
                new LocalFileEvidence.SelectedFile("video.mp4", 20),
                new LocalFileEvidence.SelectedFile("other.mp4", 20)));
        LocalFileEvidence.SelectedFile best = LocalFileEvidence.bestCandidate("video.mp4", 20, files);
        assertNotNull(best);
        assertEquals(20, best.size);
    }

    @Test public void nameOnlyMatchStaysPossible() {
        // Telegram may store a recompressed copy, so a different size does not erase a name match.
        LocalFileEvidence.SelectedFile best = LocalFileEvidence.bestCandidate("clip.mp4", 999,
                Collections.singletonList(new LocalFileEvidence.SelectedFile("clip.mp4", 123)));
        assertNotNull(best);
        assertEquals(123, best.size);
        assertTrue(LocalFileEvidence.hasName(best, "clip.mp4"));
        assertFalse(LocalFileEvidence.hasSize(best, 999));
    }

    @Test public void noMatchCasesStayHonest() {
        assertNull(LocalFileEvidence.bestCandidate("missing.bin", 5,
                Collections.singletonList(new LocalFileEvidence.SelectedFile("other.bin", 5))));
        // Empty or missing names never match, so they cannot fabricate a possible match.
        assertNull(LocalFileEvidence.bestCandidate("", 5,
                Collections.singletonList(new LocalFileEvidence.SelectedFile("", 5))));
        assertNull(LocalFileEvidence.bestCandidate(null, 5,
                Collections.singletonList(new LocalFileEvidence.SelectedFile("x", 5))));
        assertNull(LocalFileEvidence.bestCandidate("x", 5, null));
        // Size equality needs two positive sizes; an unknown size is not a size match.
        assertFalse(LocalFileEvidence.hasSize(new LocalFileEvidence.SelectedFile("x", -1), 5));
        assertFalse(LocalFileEvidence.hasSize(new LocalFileEvidence.SelectedFile("x", 5), 0));
        // Same size under a different name is no match.
        assertNull(LocalFileEvidence.bestCandidate("a.bin", 5,
                Collections.singletonList(new LocalFileEvidence.SelectedFile("b.bin", 5))));
    }
}
