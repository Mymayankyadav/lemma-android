package io.github.mymayankyadav.lemma.intake;

import io.github.mymayankyadav.lemma.MoneyMessageParser;
import java.text.Normalizer;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Routes metadata first, then opens content only for an eligible and enabled branch. */
public final class LemmaNotificationListener {
    private static final int MAX_FIELD_LENGTH = 2048;
    private static final Pattern FORMAT_MARKS = Pattern.compile("\\p{Cf}");
    private static final Pattern DASH = Pattern.compile("\\p{Pd}");
    private static final Pattern SPACE = Pattern.compile("[\\s\\p{Z}\\p{Cc}]+");
    private static final Pattern AUTH = Pattern.compile(
        "\\b(?:o[. _-]*t[. _-]*p|one[ -]?time|verif(?:y|ication)|sign(?:ed|ing)?[ -]?(?:in(?:to)?|on|up)|"
        + "log(?:g(?:ed|ing))?[ -]?(?:in(?:to)?|on)|password|pass[ -]?code|pin|cvv|[2m]fa|authentication|authenticate|"
        + "code|magic link|security (?:alert|check)|new (?:device|browser)|account recovery|two[ -]?factor|do not share|"
        + "never share|use [\\p{Nd} -]{4,20} to continue)\\b"
        + "|ओटीपी|पासवर्ड|सत्यापन कोड|साइन इन|पिन|सीवीवी",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern CODE_ONLY = Pattern.compile("^(?:\\p{Nd}[ -]*){4,8}[.!]?$");

    private LemmaNotificationListener() {}

    public static final class Content {
        private final CharSequence title;
        private final CharSequence text;
        private final CharSequence bigText;

        public Content(CharSequence title, CharSequence text, CharSequence bigText) {
            this.title = title;
            this.text = text;
            this.bigText = bigText;
        }

        // Keep Money's original big-text preference and empty-field defaults.
        private String moneyText() {
            CharSequence body = bigText != null ? bigText : text;
            return (title == null ? "" : title) + " " + (body == null ? "" : body);
        }
    }

    public static <C> ActivityNotificationParser.Event route(String packageName, long postedAt,
            BooleanSupplier lifeEnabled, Supplier<C> captureMoneyConsent, BiConsumer<C, String> receiveMoney,
            Supplier<Content> readContent) {
        if (MoneyMessageParser.allowedPackage(packageName)) {
            C consent = captureMoneyConsent.get();
            if (consent != null) {
                Content content = readContent.get();
                if (content != null) receiveMoney.accept(consent, content.moneyText());
            }
            return null;
        }

        ActivityNotificationParser.Provider provider = ActivityNotificationParser.providerFor(packageName);
        if (provider == null || postedAt <= 0 || !lifeEnabled.getAsBoolean()) return null;
        Content content = readContent.get();
        if (content == null) return null;
        String title = normalize(content.title);
        String text = normalize(content.text);
        String bigText = normalize(content.bigText);
        if (title == null || text == null || bigText == null
            || AUTH.matcher(title + " " + text + " " + bigText).find()
            || CODE_ONLY.matcher(title).matches() || CODE_ONLY.matcher(text).matches()
            || CODE_ONLY.matcher(bigText).matches()) return null;

        return ActivityNotificationParser.parse(provider, postedAt, title, text, bigText);
    }

    // Reject the whole Life message if any field is too large to screen.
    private static String normalize(CharSequence field) {
        if (field == null) return "";
        if (field.length() > MAX_FIELD_LENGTH) return null;
        String normalized = Normalizer.normalize(field, Normalizer.Form.NFKC);
        String unformatted = FORMAT_MARKS.matcher(normalized).replaceAll("");
        String plainDashes = DASH.matcher(unformatted).replaceAll("-");
        return SPACE.matcher(plainDashes).replaceAll(" ").trim();
    }
}
