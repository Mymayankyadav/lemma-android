package io.github.mymayankyadav.lemma;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Raw text exists only on this stack. No body, OTP, full account number or URL leaves this parser. */
public final class MoneyMessageParser {
    private MoneyMessageParser() {}
    private static final Pattern BANK = Pattern.compile("^(?:[A-Z]{2}-)?(?:HDFCBK|HDFCBN|ICICIB|ICICIT|SBIINB|SBIPSG|SBIUPI|AXISBK|AXISMR|KOTAKB|KOTAKM|IDFCFB|IDFCBK|PNBSMS|BOIIND|CANBNK|IACBNK|IOBCHN|UNIONB)$");
    private static final Pattern PRIVATE = Pattern.compile("(?i)\\b(?:otp|one[ -]?time|verification code|login code|password|pin|cvv)\\b|ओटीपी|पासवर्ड|पिन|सीवीवी");
    private static final Pattern AMOUNT = Pattern.compile("(?i)(?:INR|Rs\\.?|₹|रु\\.?|रुपये)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)(?![0-9]|\\.[0-9])");
    private static final Pattern DEBIT = Pattern.compile("(?i)\\b(?:debited|spent|paid|payment of|sent|withdrawn|purchase(?:d)?)\\b|डेबिट|भुगतान (?:किया|हुआ)|निकाले गए");
    private static final Pattern CREDIT = Pattern.compile("(?i)\\b(?:credited|received|refunded|refund of)\\b|क्रेडिट|प्राप्त हुए|जमा (?:हुआ|हुए)|वापस मिले");
    private static final Pattern FAILED = Pattern.compile("(?i)\\b(?:failed|declined|unsuccessful|request|collect|offer|cashback offer|due|reminder|minimum due)\\b|असफल|विफल|अनुरोध|बकाया|ऑफर");
    private static final Pattern MASK = Pattern.compile("(?i)(?:a/c|acct?|account|card|खाता|खाते|कार्ड)\\s*(?:no\\.?|number|ending(?: in)?|संख्या|x|[*•X])?\\s*[*•Xx-]*([0-9]{2,4})(?![0-9])");
    // A bare “UPI” often introduces prose. Require an identifier with a digit and an explicit
    // boundary so words such as “transaction” cannot become matching evidence.
    private static final Pattern REFERENCE = Pattern.compile(
        "(?i)\\b(?:UPI|UTR|RRN|ref(?:erence)?|txn|transaction)\\b"
        + "(?:\\s+(?:ref(?:erence)?|txn|transaction)\\b)?(?:\\s+(?:no\\.?|number|id)\\b)?"
        + "[\\s:#.-]+(?=[A-Z0-9]*[0-9])([A-Z0-9]{8,35})\\b");
    private static final Pattern MERCHANT = Pattern.compile("(?i)\\b(?:to|at|from)\\s+([\\p{L}\\p{N} .&_-]{2,80}?)(?=\\s+(?:on|via|ref|upi|avl|available|bal|txn)\\b|[;.]|$)");
    public static final class Alert {
        public final long amountMinor, occurredAt;
        public final String source, sender, accountMask, reference, merchantText, bodyHash;
        Alert(long amount, long at, String kind, String sender, String mask, String reference, String merchant, String hash) {
            this.amountMinor=amount; this.occurredAt=at; this.source=kind; this.sender=sender;
            this.accountMask=mask; this.reference=reference; this.merchantText=merchant; this.bodyHash=hash;
        }
    }
    public static boolean allowedPackage(String name) {
        return "com.google.android.apps.nbu.paisa.user".equals(name) || "com.phonepe.app".equals(name)
            || "net.one97.paytm".equals(name) || "in.org.npci.upiapp".equals(name);
    }
    public static boolean allowedSender(String sender) {
        return sender != null && BANK.matcher(sender.toUpperCase(Locale.ROOT)).matches();
    }
    public static Alert parse(String source, String sender, String raw, long at) {
        if (raw==null || raw.length()>4096 || at<=0 || at>System.currentTimeMillis()+300000) return null;
        if (!("sms".equals(source) ? allowedSender(sender) : "notification".equals(source) && allowedPackage(sender))) return null;
        String text=Normalizer.normalize(raw,Normalizer.Form.NFKC).replaceAll("[\\p{Cntrl}]"," ").replaceAll("\\s+"," ").trim();
        StringBuilder digits=new StringBuilder(text.length());
        for(int index=0;index<text.length();index++) {
            char value=text.charAt(index);
            digits.append(value>='०'&&value<='९'?(char)('0'+value-'०'):value);
        }
        text=digits.toString();
        if (PRIVATE.matcher(text).find() || FAILED.matcher(text).find()) return null;
        boolean debit=DEBIT.matcher(text).find(), credit=CREDIT.matcher(text).find();
        if (debit==credit) return null;
        Matcher money=AMOUNT.matcher(text);
        Matcher direction=(debit?DEBIT:CREDIT).matcher(text); direction.find();
        String transactionAmount=null;
        while(money.find()) {
            String before=text.substring(Math.max(0,money.start()-24),money.start());
            if(Pattern.compile("(?i)(?:avl|available|balance|bal)[ .:]*(?:INR|Rs\\.?)?[ .:]*$").matcher(before).find()) continue;
            if(Math.min(Math.abs(money.start()-direction.end()),Math.abs(direction.start()-money.end()))>64) continue;
            if(transactionAmount!=null) return null;
            transactionAmount=money.group(1);
        }
        if(transactionAmount==null || !transactionAmount.matches("(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,2}(?:,[0-9]{2})*,[0-9]{3})(?:\\.[0-9]{1,2})?")) return null;
        long amount;
        try { amount=new BigDecimal(transactionAmount.replace(",","")).movePointRight(2).setScale(0,RoundingMode.UNNECESSARY).longValueExact(); }
        catch(ArithmeticException | NumberFormatException invalid) { return null; }
        if(amount<=0 || amount>9007199254740991L) return null;
        Matcher mask=MASK.matcher(text), ref=REFERENCE.matcher(text), merchant=MERCHANT.matcher(text);
        String account=mask.find()?mask.group(1):null;
        if("sms".equals(source) && account==null) return null;
        String reference=ref.find()?ref.group(1):null, name=merchant.find()?merchant.group(1).trim().replaceAll("[0-9]{5,}","••••"):"";
        String hash=sha256(source+"|"+sender+"|"+at+"|"+text);
        if(hash==null) return null;
        return new Alert(debit?-amount:amount,at,source,sender,account,reference,name,hash);
    }
    private static String sha256(String text) {
        try {
            byte[] bytes=MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder result=new StringBuilder(64);
            for(byte b:bytes) result.append(String.format(Locale.ROOT,"%02x",b&255));
            return result.toString();
        } catch(Exception unavailable) { return null; }
    }
}
