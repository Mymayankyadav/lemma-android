package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;
import org.junit.Test;

/** Pure-Java fixtures; no device SMS, permission or real bank message is accessed. */
public final class MoneyMessageParserTest {
    private static void check(boolean value, String label) { assertTrue(label, value); }

    @Test public void parsesOnlyAllowlistedUnambiguousAlerts() {
        long at=System.currentTimeMillis();
        String[] senders={"HDFCBK","VM-HDFCBK","ICICIB","SBIUPI","AXISBK","KOTAKB","IDFCFB","PNBSMS"};
        for(String sender:senders) {
            MoneyMessageParser.Alert alert=MoneyMessageParser.parse("sms",sender,"INR 450.29 debited from A/c **1234 to CAMPUS STORE on 28-Nov. Ref 123456789012. Avl bal INR 21,480.00",at);
            check(alert!=null && alert.amountMinor==-45029,"Exact transaction amount: "+sender);
            check("1234".equals(alert.accountMask),"Only account suffix");
            check(alert.bodyHash.length()==64 && !alert.bodyHash.contains("CAMPUS"),"Opaque hash");
        }
        MoneyMessageParser.Alert credit=MoneyMessageParser.parse("sms","HDFCBK","A/c XX1234 credited with INR 62,000.00 from SALARY on 28-Nov. Avl bal Rs 83,480.00",at);
        check(credit!=null && credit.amountMinor==6200000,"Credit direction");
        MoneyMessageParser.Alert reordered=MoneyMessageParser.parse("sms","HDFCBK","Avl bal INR 5,000. A/c XX1234 debited Rs 120 at CAFE",at);
        check(reordered!=null && reordered.amountMinor==-12000,"Balance before amount is not transaction");
        String[] rejected={
            "OTP 123456 for INR 450 debited A/c XX1234", "Your PIN is 1234. INR 450 paid A/c XX1234",
            "INR 450 payment request for A/c XX1234", "INR 450 debited failed for A/c XX1234",
            "INR 450 due for card XX1234", "INR 1.234 debited A/c XX1234", "INR 1,2 debited A/c XX1234",
            "INR 0 debited A/c XX1234", "INR 450 debited A/c 123456789012", "INR 450 debited and INR 450 credited A/c XX1234",
            "INR 450 debited plus INR 20 fee A/c XX1234", "INR 450 paid cashback offer A/c XX1234",
            "INR 90071992547410 debited A/c XX1234", "Your verification code: 123456. INR 450 paid A/c XX1234"
        };
        for(int i=0;i<rejected.length;i++) check(MoneyMessageParser.parse("sms","HDFCBK",rejected[i],at)==null,"Reject private/ambiguous fixture "+i);
        check(MoneyMessageParser.parse("sms","MYFRND","INR 120 debited A/c XX1234",at)==null,"Untrusted SMS sender");
        check(MoneyMessageParser.parse("notification","com.untrusted.app","Paid ₹120 to CAFE",at)==null,"Untrusted package");
        MoneyMessageParser.Alert notification=MoneyMessageParser.parse("notification","com.phonepe.app","Paid ₹120 to CAFE",at);
        check(notification!=null && notification.amountMinor==-12000,"Allowlisted notification");
        check(MoneyMessageParser.parse("sms","HDFCBK","INR 120 debited A/c XX1234",at+86400000)==null,"Reject future observation");
        check(MoneyMessageParser.parse("sms","HDFCBK",new String(new char[4097]),at)==null,"Bound raw input");
        String[] transactional={
            "A/c XX1234 debited Rs. 120.00 at CAFE", "INR 250.50 spent on card **1234 at STORE",
            "Rs 1,00,000.25 credited A/c XX1234 from SALARY", "INR 75 refunded to account XX1234",
            "खाता XX१२३४ से ₹१२०.५० डेबिट", "खाते XX१२३४ में ₹८० क्रेडिट"
        };
        long[] amounts={-12000,-25050,10000025,7500,-12050,8000};
        for(String sender:senders) for(int index=0;index<transactional.length;index++) {
            MoneyMessageParser.Alert fixture=MoneyMessageParser.parse("sms",sender,transactional[index],at);
            check(fixture!=null&&fixture.amountMinor==amounts[index],"Bank/language fixture "+sender+"/"+index);
        }
        String[] apps={"com.phonepe.app","com.google.android.apps.nbu.paisa.user","net.one97.paytm","in.org.npci.upiapp"};
        for(String app:apps) {
            MoneyMessageParser.Alert fixture=MoneyMessageParser.parse("notification",app,"Paid ₹49.95 to STORE",at);
            check(fixture!=null&&fixture.amountMinor==-4995,"Allowlisted app fixture "+app);
            check(MoneyMessageParser.parse("notification",app,"भुगतान किया ₹१२० ओटीपी १२३४५६",at)==null,"Hindi credential excluded "+app);
            check(MoneyMessageParser.parse("notification",app,"₹१२० भुगतान अनुरोध",at)==null,"Hindi collect excluded "+app);
        }
    }

    @Test public void sentencePunctuationCanFollowTheTransactionAmount() {
        long at = System.currentTimeMillis();
        for (String price : new String[] {"120", "120.00"}) {
            MoneyMessageParser.Alert alert = MoneyMessageParser.parse("sms", "HDFCBK",
                "A/c XX1234 debited INR " + price + ". Ref 123456789012.", at);
            assertNotNull(alert);
            assertEquals(-12000L, alert.amountMinor);
        }
    }

    @Test public void referenceComesFromAnIdentifierInTheAlert() {
        long at = System.currentTimeMillis();
        String debit = "INR 120 debited from A/c XX1234 via UPI ";
        for (String label : new String[] {"Ref No.", "transaction ID:", "reference number", "UTR:", "RRN", ""}) {
            MoneyMessageParser.Alert alert = MoneyMessageParser.parse("sms", "HDFCBK", debit + label + " AB1234567890", at);
            assertNotNull(alert);
            assertEquals(label, "AB1234567890", alert.reference);
        }
        MoneyMessageParser.Alert prose = MoneyMessageParser.parse("sms", "HDFCBK", debit + "transaction successful", at);
        assertNotNull(prose);
        assertNull(prose.reference);
    }
}
