package org.telegram.ui;

import org.junit.Test;
import com.radolyn.ayugram.transfer.TransferPeerBinding;
import com.radolyn.ayugram.transfer.LockedTransferJob;

import java.util.ArrayList;
import java.util.HashSet;

import static com.radolyn.ayugram.transfer.TransferPeerBinding.*;
import static org.junit.Assert.*;

public class TransferPeerBindingTest {
    @Test public void nativeChannelBelowBotApiCutoffUsesChannel() {
        assertEquals(CHANNEL, resolve(UNKNOWN, CHANNEL, -1234567890L, 48));
        assertEquals(CHANNEL, resolve(CHANNEL, CHANNEL, -1234567890L, -48));
    }

    @Test public void onlyKnownGlobalPeersUseGlobalRoute() {
        assertEquals(GROUP, resolve(UNKNOWN, GROUP, -123L, 0));
        assertEquals(USER, resolve(USER, USER, 42L, 0));
        assertEquals(UNKNOWN, resolve(UNKNOWN, UNKNOWN, -123L, 0));
        assertEquals(UNKNOWN, resolve(CHANNEL, GROUP, -123L, 9));
        assertEquals(UNKNOWN, resolve(CHANNEL, CHANNEL, -123L, 0));
    }

    @Test public void rejectsDifferentChatEvenWithMatchingMessageId() {
        assertTrue(matches(CHANNEL, -212L, CHANNEL, -212L));
        assertFalse(matches(CHANNEL, -212L, GROUP, -212L));
        assertFalse(matches(CHANNEL, -212L, CHANNEL, -213L));
        assertFalse(matches(UNKNOWN, 0, UNKNOWN, 0));
    }

    @Test public void accepts80FromBoundChannelAndRejectsCollisionAndUnrequestedId() {
        HashSet<Integer> requested = new HashSet<>();
        HashSet<Integer> seen = new HashSet<>();
        for (int i = 2; i <= 81; i++) requested.add(i);
        for (int id : requested) {
            assertTrue(acceptResult(requested, seen, id, false, CHANNEL, -123L, CHANNEL, -123L));
        }
        assertEquals(80, seen.size());
        assertFalse(acceptResult(requested, seen, 2, false, CHANNEL, -123L, CHANNEL, -123L));
        assertFalse(acceptResult(requested, new HashSet<>(), 2, false, CHANNEL, -123L, GROUP, -123L));
        assertFalse(acceptResult(requested, new HashSet<>(), 82, false, CHANNEL, -123L, CHANNEL, -123L));
        assertTrue(acceptResult(requested, new HashSet<>(), 2, true, CHANNEL, -123L, USER, 0));
        assertFalse(acceptResult(requested, new HashSet<>(), 2, true, CHANNEL, -123L, CHANNEL, -456L));
    }

    @Test public void legacyOwnerMustBeConfirmedAndReplacementCannotResume() {
        assertFalse(ownerMatches(0, 42));
        assertFalse(ownerMatches(42, 0));
        assertFalse(ownerMatches(42, 43));
        assertTrue(ownerMatches(42, 42));
    }

    @Test public void bindingFailureLeavesExistingReceiptAnd80PendingIntact() {
        LockedTransferJob j = new LockedTransferJob();
        ArrayList<Integer> ids = new ArrayList<>();
        for (int i = 1; i <= 81; i++) ids.add(i);
        j.setIds(ids);
        j.markInflight(1);
        j.markDone(1, true);
        j.noteSent(1, 212764, 1);
        assertEquals(UNKNOWN, resolve(CHANNEL, GROUP, -123L, 0));
        assertEquals(80, j.count(LockedTransferJob.PENDING));
        assertTrue(j.sentReceipts.get(1).startsWith("#212764"));
    }
}
