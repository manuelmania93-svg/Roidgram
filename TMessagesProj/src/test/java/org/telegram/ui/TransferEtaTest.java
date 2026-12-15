package org.telegram.ui;

import com.radolyn.ayugram.transfer.TransferEta;
import org.junit.Test;
import static org.junit.Assert.*;

public class TransferEtaTest {
    @Test public void wholePercentsBelowNinetyNine() {
        assertEquals("0", TransferEta.percentText(0f));
        assertEquals("50", TransferEta.percentText(0.5f));
        assertEquals("98", TransferEta.percentText(0.987f));
        assertEquals("98", TransferEta.percentText(0.9899f));
    }

    @Test public void oneDecimalFromNinetyNineUp() {
        assertEquals("99.0", TransferEta.percentText(0.99f));
        assertEquals("99.4", TransferEta.percentText(0.994f));
        assertEquals("99.9", TransferEta.percentText(0.9994f));
        // Flooring must never round a running download up to 100.
        assertEquals("99.9", TransferEta.percentText(0.9999f));
        assertEquals("99.9", TransferEta.percentText(0.99999f));
    }

    @Test public void doneAndUnknown() {
        assertEquals("100", TransferEta.percentText(1f));
        assertEquals("", TransferEta.percentText(-1f));
    }
}
