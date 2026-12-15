package org.telegram.ui;

import com.radolyn.ayugram.transfer.NativeTailHandoff;
import org.junit.Test;
import static org.junit.Assert.*;

public class NativeTailHandoffTest {
    @Test public void latePristineNativeBatchCanStartOnCleanSameRunIdle() {
        assertTrue(NativeTailHandoff.eligible(true, true, true, true, true, true, false, false));
    }

    @Test public void eachGuardIndependentlyBlocksStart() {
        boolean[] allowed = {true, true, true, true, true, true, false, false};
        for (int i = 0; i < allowed.length; i++) {
            boolean[] flags = allowed.clone();
            flags[i] = !flags[i];
            assertFalse("Guard " + i, NativeTailHandoff.eligible(flags[0], flags[1], flags[2], flags[3], flags[4], flags[5], flags[6], flags[7]));
        }
    }
}
