package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;
import org.junit.Test;

/** The handoff boundary accepts only the complete reviewed payment shape. */
public class MoneyUpiTest {
    private static final String PAY="upi://pay?pa=campus%40bank&pn=Campus+Shop&am=120.50&cu=INR&tr=LM0123456789ABCD";

    @Test public void acceptsReviewedPaiseAndTheConfiguredCeiling() {
        assertTrue(Links.validUpi(PAY));
        assertTrue(Links.validUpi(PAY.replace("120.50","10000.00")));
        assertTrue(Links.validUpi(PAY.replace("campus%40bank","a%40bank")));
        assertTrue(Links.validUpi(PAY+"&tn=Pens+and+paper"));
    }

    @Test public void requiresThePayeeNameAndReconciliationReference() {
        assertFalse(Links.validUpi(PAY.replace("&pn=Campus+Shop","")));
        assertFalse(Links.validUpi(PAY.replace("Campus+Shop","+++")));
        assertFalse(Links.validUpi(PAY.replace("&tr=LM0123456789ABCD","")));
        assertFalse(Links.validUpi(PAY.replace("LM0123456789ABCD","bad%20reference")));
    }

    @Test public void rejectsAmbiguousAuthoritiesAndRepeatedDecodedFields() {
        assertFalse(Links.validUpi(PAY.replace("//pay?","//user@pay?")));
        assertFalse(Links.validUpi(PAY.replace("//pay?","//pay:443?")));
        assertFalse(Links.validUpi(PAY.replace("//pay?","//pay/path?")));
        assertFalse(Links.validUpi(PAY+"&%70a=other%40bank"));
        assertFalse(Links.validUpi(PAY+"&url=https%3A%2F%2Fexample.com"));
        assertFalse(Links.validUpi(PAY+"#ignored"));
    }

    @Test public void rejectsUnreviewableTextAndAmounts() {
        assertFalse(Links.validUpi(PAY.replace("120.50","0")));
        assertFalse(Links.validUpi(PAY.replace("120.50","10000.01")));
        assertFalse(Links.validUpi(PAY.replace("120.50","1.005")));
        assertFalse(Links.validUpi(PAY.replace("120.50","1e3")));
        assertFalse(Links.validUpi(PAY.replace("Campus+Shop","Campus%0AShop")));
        assertFalse(Links.validUpi(PAY.replace("Campus+Shop","Campus%E2%80%AEShop")));
        assertFalse(Links.validUpi(PAY.replace("cu=INR","cu=USD")));
        assertFalse(Links.validUpi(PAY+"&tn="+new String(new char[81]).replace('\0','x')));
    }
}
