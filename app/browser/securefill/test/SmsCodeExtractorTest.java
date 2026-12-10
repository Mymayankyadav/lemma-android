package io.github.mymayankyadav.lemma.browser.securefill;

import java.util.Arrays;

public final class SmsCodeExtractorTest {
    public static void main(String[] args) {
        code("English bank account and amount", "062491",
                "A/c ending 5029 OTP is 062491 for signing in. Balance INR 28500.00.");
        code("Hindi bank account and amount", "081642",
                "खाते के अंतिम अंक २२८१। बैंक सत्यापन के लिए आपका ओ.टी.पी. ०८१६४२ है। राशि ₹२५०० है।");
        code("English bank rupee abbreviation and decimal amount", "493017",
                "Your OTP for Rs. 1,999.00 is 493017. Do not share.");
        code("English bank purchase described before the OTP", "493017",
                "OTP for a purchase of INR 1,999.00 on your card is 493017.");
        code("Hindi bank rupee abbreviation and decimal amount", "493017",
                "आपका ओटीपी रु. १९९९.०० के भुगतान के लिए ४९३०१७ है।");
        code("English railway train, PNR and booking reference", "704561",
                "Train 12875 OTP for railway login: 704561. PNR 4617290055, booking ref 58095.");
        code("English railway train number abbreviation before the code", "036589",
                "Your booking code for train no. 12951 is 036589.");
        code("Hindi railway with code before label", "90571628",
                "ट्रेन नंबर १२९५१। ९०५७१६२८ आपका एक बार इस्तेमाल होने वाला कोड है। PNR २३६१५९७४०२।");
        code("English shopping coupon and order", "001928",
                "Coupon code 4387 OTP is 001928. Order #2740912. Login requested.");
        code("English shopping alphanumeric order ID", "017286",
                "Order ID AB-45681 OTP is 017286.");
        code("English order number abbreviation before the OTP", "048215",
                "Your OTP for order no. 902847 is 048215.");
        code("Hindi order number abbreviation before the OTP", "048215",
                "आपका ओटीपी ऑर्डर नं. ९०२८४७ के लिए ०४८२१५ है।");
        code("Hindi shopping coupon and order", "940286",
                "कूपन कोड ६१८२, आपका खरीदारी सत्यापन कोड ९४०२८६ है। ऑर्डर आईडी ४२८५१५।");
        code("English delivery tracking and contact", "0794",
                "AWB 51420413. Your one‑time code is\n0794. Call 5550-1234 only for support.");
        code("English delivery code and postal PIN", "3652",
                "Postal PIN code 565474, your delivery PIN code is 3652.");
        code("Hindi delivery parcel and mobile", "408290",
                "पार्सल नंबर ४८२६०१ OTP: 408290 है। संपर्क मोबाइल 98765-43210।");
        code("Hindi transliteration and mixed digit scripts", "0761",
                "वन-टाइम ０७६1 है। पार्सल ६५४७२।");
        code("English complete instruction followed by bare code", "048215",
                "Use this OTP to sign in.\n048215");
        code("English code below a complete sentence", "048215",
                "Your one-time code is below.\n048215");
        code("Hindi complete instruction followed by bare code", "048215",
                "साइन इन करने के लिए इस कोड का उपयोग करें।\n०४८२१५");
        code("English next-line code with its validity statement", "048215",
                "Bank login: OTP is below.\n048215 is valid for 5 minutes.\nOrder 902847.");
        code("Hindi next-line code with its validity statement", "048215",
                "बैंक लॉगिन: ओटीपी नीचे है।\n०४८२१५ अगले ५ मिनट तक वैध है।");
        code("English next-line code followed by a separate validity sentence", "048215",
                "The OTP is below.\n048215. Valid for 5 minutes.");
        code("Hindi next-line code followed by a separate validity sentence", "048215",
                "ओटीपी नीचे है।\n०४८२१५। अगले ५ मिनट तक वैध है।");
        code("English package reference is not the code", "048215",
                "Package 902847, code is 048215");
        code("Hindi package reference is not the code", "048215",
                "पैकेज संख्या ९०२८४७, कोड है ०४८२१५");
        absent("unrelated next-line number", "The OTP is in your bank app.\n482910");
        absent("next-line reference after an instruction", "Use this OTP to sign in.\nPackage 902847");
        absent("next-line non-bare candidate", "Use this OTP to sign in.\n482910 583912");
        absent("next-line number described as a reference", "The OTP is below.\n482910 is your order number.");
        absent("validity phrase cannot hide a second candidate", "The OTP is below.\n482910 is valid for 5 minutes 583912.");
        absent("punctuated validity phrase cannot hide a second candidate",
                "The OTP is below.\n482910. Valid for 5 minutes 583912.");
        code("nearest valid number", "042917",
                "4918 was your previous attempt. Your code is 042917, then go to the next page 8409.");
        code("nearest number before a label", "468240", "Use 468240 (OTP) to sign in. 910624 is the service ID.");
        code("attached label", "057429", "OTP057429 is valid for 5 minutes.");
        code("attached hyphenated label", "057429", "OTP-057429 is valid for 5 minutes.");
        code("repeated code with both digit scripts", "2468", "2468 OTP २४६८");

        code("full validity sentence", "048215", "The OTP is below.\n048215. This code is valid for 5 minutes.");
        code("validity attached to a code label", "048215", "Your code is valid for 5 minutes: 048215.");
        code("order reference before colon", "048215", "Your OTP for order no. 902847: 048215.");
        code("English code number abbreviation", "048215", "Your delivery code no. 048215.");
        code("Hindi code number abbreviation", "048215", "आपका कोड नं. ०४८२१५ है।");
        code("explicit one-time PIN", "0794", "AWB 51420413. Your one-time PIN is 0794.");
        code("abbreviated account reference", "048215", "Your OTP for A/C no. 2281 is 048215.");
        absent("a decoy PIN is still excluded", "Your one-time delivery update: your ATM PIN is 0794.");
        absent("a coupon code abbreviation is not an OTP", "Coupon code no. 482910.");
        absent("account reference without a code", "Your OTP for A/C no. 2281.");
        absent("additional digits after full validity sentence", "The OTP is below.\n482910. This code is valid for 5 minutes 583912.");

        absent("missing label", "Account 1834. Booking 482910.");
        absent("postal and promo labels", "Postal code 6142. Promo code 462819.");
        absent("explicitly decoy numbers", "Account 4481. OTP requested for phone 5555-3333.");
        absent("long numeric run", "OTP 123456789. Ref 71248.");
        absent("short numeric run", "Code 123.");
        absent("alphanumeric identifier", "Your code is ZX123456.");
        absent("ambiguous equidistant numbers", "1234 OTP 5678");
        absent("ATM PIN after an unrelated OTP sentence", "The OTP was sent separately. Your ATM PIN is 4826.");
        absent("Hindi PIN after an unrelated code sentence", "अपने बैंक ऐप में कोड देखें। आपका पिन ४५६७ है।");
        absent("standalone PIN in the OTP sentence", "OTP requested; your PIN is 4826");
        absent("standalone Hindi PIN in a code sentence", "कोड के लिए आपका पिन ४५६७ है");
        absent("abbreviated Hindi order number is still a decoy", "ओटीपी के लिए ऑर्डर नं. ९०२८४७ चाहिए।");
        absent("unlabelled number after an OTP sentence", "The OTP is in the app. Contact us on 482910.");
        absent("order number abbreviation does not connect separate sentences",
                "The OTP is in the app. Order no. 902847: call 482910.");
        absent("an abbreviated order number does not make a support number a code",
                "OTP already sent for order no. 902847: call 482910 for help.");
        absent("an abbreviated order number does not make a contact number a code",
                "Your OTP was sent for order no. 902847, contact us at 482910.");
        absent("a Hindi order number does not make a following call instruction a code",
                "ओटीपी ऑर्डर नं. ९०२८४७ के लिए ४८२९१० पर कॉल करें।");
        absent("unlabelled number after a real sentence break following a decimal amount",
                "The OTP is in your bank app for Rs. 1,999.00. Contact us on 482910.");
        absent("PIN in the same sentence as an amount and an OTP mention",
                "For OTP requests about Rs. 1,999.00 your PIN is 4826");
        absent("card number after a payment qualifier",
                "OTP for a purchase of INR 1,999.00 on your card number is 4826.");
        absent("card PIN after an OTP mention",
                "Someone requested an OTP and the PIN for a purchase of INR 1,999.00 on your card is 4826.");
        absent("Hindi amount with no code", "ओटीपी के बिना राशि रु. ४९३०१७ है।");
        absent("missing message", null);
        System.out.println("A19_SMS_EXTRACTION_PASS");
    }

    private static void code(String name, String expected, String message) {
        char[] actual = SmsCodeExtractor.extract(message);
        try {
            if (!Arrays.equals(expected.toCharArray(), actual)) throw new AssertionError(name);
        } finally {
            if (actual != null) Arrays.fill(actual, '\u0000');
        }
    }

    private static void absent(String name, String message) {
        char[] actual = SmsCodeExtractor.extract(message);
        if (actual == null) return;
        Arrays.fill(actual, '\u0000');
        throw new AssertionError(name);
    }
}
