package org.telegram.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
}
