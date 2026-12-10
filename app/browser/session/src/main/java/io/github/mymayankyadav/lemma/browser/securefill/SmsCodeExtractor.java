package io.github.mymayankyadav.lemma.browser.securefill;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Extracts a code from an SMS shared by the owner. The caller owns the returned digits. */
public final class SmsCodeExtractor {
    private static final String LETTER = "[\\p{L}\\p{M}_]";
    private static final String SEPARATOR = "[\\h\\-‐‑–]+";
    private static final String RUPEE_ABBREVIATION = "(?:rs|रु|रू)";
    private static final String CURRENCY = "(?:₹|inr|usd|" + RUPEE_ABBREVIATION + "\\.?)";
    private static final String REFERENCE_LABEL = "(?:awb|booking|invoice|order|package|parcel|pnr|ref(?:erence)?"
            + "|shipment|ticket|tracking|train|transaction|ट्रेन|टिकट|बुकिंग|ऑर्डर|पैकेज|पार्सल|खेप|संदर्भ)";
    private static final String NUMBER_ABBREVIATION = "(?:no|नं)";
    private static final String ABBREVIATED_REFERENCE = "(?:" + REFERENCE_LABEL + "|a\\h*/\\h*c|account|acct)\\h+" + NUMBER_ABBREVIATION + "\\.\\h*\\p{Nd}+";
    private static final String OTHER_CODE_TYPE = "(?:area|country|coupon|discount|error|hsn|ifsc|postal(?:\\h+pin)?"
            + "|product|promo|referral|upi\\h+pin|zip|कूपन|छूट|डाक(?:\\h+पिन)?|यूपीआई\\h+पिन|उत्पाद)";
    private static final int IGNORE_CASE = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final Pattern CODE_LABEL = Pattern.compile("(?<!" + LETTER + ")"
            + "(?:otp|code|one" + SEPARATOR + "time|ओ[\\h.\\-]*टी[\\h.\\-]*पी\\.?|कोड|वन"
            + SEPARATOR + "टाइम|एकबारगी|एक" + SEPARATOR + "बार)"
            + "(?!" + LETTER + ")", IGNORE_CASE);
    private static final Pattern OTHER_CODE = Pattern.compile("(?<!" + LETTER + ")" + OTHER_CODE_TYPE
            + SEPARATOR + "\\z", IGNORE_CASE);
    private static final Pattern OTHER_NUMBER = Pattern.compile("(?<!" + LETTER + ")"
            + "(?:a\\h*/\\h*c|account|acct|amount|balance|card|helpline|mobile|phone|pin|" + CURRENCY
            + "|खाता|खाते|कार्ड|फोन|मोबाइल|पिन|राशि|" + REFERENCE_LABEL + "|"
            + OTHER_CODE_TYPE + SEPARATOR + "(?:code|कोड))"
            + "(?:\\h+(?:" + NUMBER_ABBREVIATION + "\\.?|number|id|ending|ends|in|with|is|last|four|4"
            + "|का|की|के|में|संख्या|नंबर|नम्बर|आईडी|आखिरी|अंतिम|चार|अंक)){0,5}"
            + "[\\h:#=*xX.\\-–•]*\\z", IGNORE_CASE);
    private static final Pattern PAYMENT_ON_CARD = Pattern.compile("\\h+for\\h+(?:(?:an?|the|your|this)\\h+)?"
            + "(?:payment|purchase|transaction)\\h+(?:of\\h+)?" + CURRENCY + "\\h*\\p{Nd}+(?:,\\p{Nd}+)*(?:\\.\\p{Nd}+)?"
            + "\\h+on\\h+(?:(?:your|the)\\h+)?card\\h+is[\\h:#=]*", IGNORE_CASE);
    private static final Pattern OTHER_UNIT = Pattern.compile("\\h*(?:₹|(?:inr|rs|rupees?|usd|mins?|minutes?|"
            + "hours?|रुपये|रुपए|मिनट|घंटे)(?!" + LETTER + "))", IGNORE_CASE);
    private static final Pattern DIGITS = Pattern.compile("\\p{Nd}+");
    // Only the last alternative captures a break. The first two match periods inside an amount.
    private static final Pattern SENTENCE_PUNCTUATION = Pattern.compile("(?<=\\p{Nd})\\.(?=\\p{Nd})"
            + "|(?<![\\p{L}\\p{M}\\p{N}_])" + RUPEE_ABBREVIATION + "\\.(?=\\h*\\p{Nd})"
            + "|([.!?;।॥])", IGNORE_CASE);
    private static final Pattern CODE_NUMBER = Pattern.compile("\\h+" + NUMBER_ABBREVIATION + "\\.\\h*", IGNORE_CASE);
    private static final Pattern ONE_TIME_PIN = Pattern.compile("\\h+pin(?:\\h+is)?[\\h:=]*", IGNORE_CASE);
    private static final Pattern AFTER_CODE_DIGITS = Pattern.compile("\\p{Nd}[.]\\h+this\\h+\\z", IGNORE_CASE);
    private static final Pattern VALIDITY_LABEL = Pattern.compile("\\h+is\\h+valid\\h+for\\h+\\p{Nd}", IGNORE_CASE);
    // Cross a reference abbreviation only when the whole clause identifies the candidate as the code.
    private static final Pattern CODE_AFTER_REFERENCE = Pattern.compile(
            "\\h+(?:for\\h+(?:(?:your|the|this)\\h+)?" + ABBREVIATED_REFERENCE + "(?:\\h+is\\h*[:=]?|\\h*:)\\h*"
            + "|" + ABBREVIATED_REFERENCE + "\\h+के\\h+लिए\\h+(?=\\p{Nd}+\\h+है(?!" + LETTER + ")))", IGNORE_CASE);
    // A code on the immediately following line can follow a complete instruction.
    // Never cross an arbitrary sentence or accept a labelled reference number as that code.
    private static final Pattern NEXT_CODE_LINE = Pattern.compile("[^\\r\\n.!?;।॥\\p{Nd}]*[.!?।॥]\\h*\\R\\h*");
    private static final Pattern NEXT_LINE_INSTRUCTION = Pattern.compile("(?<!" + LETTER + ")"
            + "(?:enter|use|type|below|following|डालें|दर्ज|उपयोग|इस्तेमाल|नीचे)(?!" + LETTER + ")", IGNORE_CASE);
    private static final Pattern CODE_LINE_END = Pattern.compile("(?:[.।॥]?\\h+(?:(?:(?:this\\h+code\\h+)?is\\h+)?valid\\h+for\\h+"
            + "\\p{Nd}{1,3}\\h+(?:seconds?|minutes?|hours?)"
            + "|(?:अगले\\h+)?\\p{Nd}{1,3}\\h+(?:सेकंड|मिनट|घंटे)\\h+(?:तक|के\\h+लिए)"
            + "\\h+(?:वैध|मान्य)(?:\\h+है)?))?[.!।॥]?\\h*(?:\\R|\\z)", IGNORE_CASE);
    private static final String NUMBER_JOINERS = ".,/-‐‑–:٫٬";
    private static final String IDENTIFIER_JOINERS = "-‐‑–/";

    private SmsCodeExtractor() {}

    public static char[] extract(String message) {
        if (message == null) return null;
        List<Span> labels = new ArrayList<>();
        var label = CODE_LABEL.matcher(message);
        var otherCode = OTHER_CODE.matcher(message);
        while (label.find()) {
            boolean generic = message.regionMatches(true, label.start(), "code", 0, 4)
                    || message.startsWith("कोड", label.start());
            if (!generic || !otherCode.region(0, label.start()).find()
                    && !(AFTER_CODE_DIGITS.matcher(message).region(0, label.start()).find()
                        && VALIDITY_LABEL.matcher(message).region(label.end(), message.length()).lookingAt())) {
                labels.add(new Span(label.start(), label.end()));
            }
        }
        if (labels.isEmpty()) return null;

        var number = DIGITS.matcher(message);
        var prefix = OTHER_NUMBER.matcher(message);
        var payment = PAYMENT_ON_CARD.matcher(message);
        var units = OTHER_UNIT.matcher(message);
        var punctuation = SENTENCE_PUNCTUATION.matcher(message).useTransparentBounds(true);
        var afterReference = CODE_AFTER_REFERENCE.matcher(message).useTransparentBounds(true);
        Span best = null;
        long bestDistance = Long.MAX_VALUE;
        boolean ambiguous = false;
        while (number.find()) {
            int start = number.start();
            int end = number.end();
            int size = message.codePointCount(start, end);
            if (size < 4 || size > 8 || joinedToNumber(message, start, end)
                    || units.region(end, message.length()).lookingAt()) continue;
            boolean otherNumber = prefix.region(0, start).find();
            int attachedBefore = attachedBefore(message, start);
            int attachedAfter = attachedAfter(message, end);
            for (Span cue : labels) {
                if ((attachedBefore >= 0 && cue.end != attachedBefore)
                        || (attachedAfter >= 0 && cue.start != attachedAfter)) continue;
                // In this payment phrase, "is" refers back to the OTP label rather than to the card.
                if (otherNumber && (cue.end > start || !(payment.region(cue.end, start).matches()
                        || message.regionMatches(true, cue.start, "one", 0, 3)
                            && ONE_TIME_PIN.matcher(message).region(cue.end, start).matches()))) continue;
                int gapStart = Math.min(end, cue.end);
                int gapEnd = Math.max(start, cue.start);
                // An OTP mention in another sentence is not evidence that these digits are a code.
                if (crossesSentence(punctuation, gapStart, gapEnd)
                        && !explicitNextLine(message, cue, start, end)
                        && (cue.end >= start || !(afterReference.region(cue.end, start).matches()
                            || CODE_NUMBER.matcher(message).region(cue.end, start).matches()))) continue;
                long distance = gapEnd - gapStart;
                if (distance < bestDistance) {
                    best = new Span(start, end);
                    bestDistance = distance;
                    ambiguous = false;
                } else if (distance == bestDistance && !sameDigits(message, best, start, end)) {
                    ambiguous = true;
                }
            }
        }
        return best == null || ambiguous ? null : asciiDigits(message, best);
    }

    private static boolean explicitNextLine(String message, Span cue, int start, int end) {
        if (cue.end >= start || !NEXT_CODE_LINE.matcher(message).region(cue.end, start).matches()
                || !CODE_LINE_END.matcher(message).region(end, message.length()).lookingAt()) return false;
        // The directive must be on the label's own line, not in an earlier sentence.
        int lineStart = Math.max(message.lastIndexOf('\n', cue.start - 1),
                message.lastIndexOf('\r', cue.start - 1)) + 1;
        var previous = SENTENCE_PUNCTUATION.matcher(message).useTransparentBounds(true).region(lineStart, cue.start);
        while (previous.find()) {
            if (previous.start(1) >= 0) lineStart = previous.end();
        }
        return NEXT_LINE_INSTRUCTION.matcher(message).region(lineStart, start).find();
    }

    private static boolean crossesSentence(Matcher punctuation, int start, int end) {
        punctuation.region(start, end);
        while (punctuation.find()) {
            if (punctuation.start(1) >= 0) return true;
        }
        return false;
    }

    private static int attachedBefore(String message, int start) {
        if (start > 0 && Character.isUnicodeIdentifierPart(message.codePointBefore(start))) return start;
        if (start > 1 && IDENTIFIER_JOINERS.indexOf(message.charAt(start - 1)) >= 0
                && Character.isUnicodeIdentifierPart(message.codePointBefore(start - 1))) return start - 1;
        return -1;
    }

    private static int attachedAfter(String message, int end) {
        if (end < message.length() && Character.isUnicodeIdentifierPart(message.codePointAt(end))) return end;
        if (end + 1 < message.length() && IDENTIFIER_JOINERS.indexOf(message.charAt(end)) >= 0
                && Character.isUnicodeIdentifierPart(message.codePointAt(end + 1))) return end + 1;
        return -1;
    }

    private static boolean joinedToNumber(String message, int start, int end) {
        return (start > 1 && NUMBER_JOINERS.indexOf(message.charAt(start - 1)) >= 0
                    && Character.isDigit(message.codePointBefore(start - 1)))
                || (end + 1 < message.length() && NUMBER_JOINERS.indexOf(message.charAt(end)) >= 0
                    && Character.isDigit(message.codePointAt(end + 1)));
    }

    private static boolean sameDigits(String message, Span left, int start, int end) {
        int index = left.start;
        while (index < left.end && start < end) {
            int first = message.codePointAt(index);
            int second = message.codePointAt(start);
            if (Character.digit(first, 10) != Character.digit(second, 10)) return false;
            index += Character.charCount(first);
            start += Character.charCount(second);
        }
        return index == left.end && start == end;
    }

    private static char[] asciiDigits(String message, Span span) {
        char[] digits = new char[message.codePointCount(span.start, span.end)];
        int index = span.start;
        for (int digit = 0; digit < digits.length; digit++) {
            int point = message.codePointAt(index);
            digits[digit] = (char) ('0' + Character.digit(point, 10));
            index += Character.charCount(point);
        }
        return digits;
    }

    private record Span(int start, int end) {}
}
