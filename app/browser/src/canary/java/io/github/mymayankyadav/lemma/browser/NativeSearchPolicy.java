package io.github.mymayankyadav.lemma.browser;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

final class NativeSearchPolicy {
    private static final String DIGIT_SEPARATOR = "[\\s\\p{Z}\\p{Pd}._/]*+";
    private static final Pattern FORMATTING = Pattern.compile("\\p{Cf}");
    // B28 suppresses four-digit runs anywhere in the query, including a code before its label.
    private static final Pattern LONG_DIGITS = Pattern.compile("\\p{Nd}{4}");
    private static final Pattern NUMERIC_CODE = Pattern.compile("\\s*(?:\\p{Nd}" + DIGIT_SEPARATOR + "){4,}\\s*");
    private static final Pattern GROUPED_NUMBER = Pattern.compile("(?:\\p{Nd}" + DIGIT_SEPARATOR + "){4}");
    private static final String SECRET_LABEL =
            "\\b(?:otp|pin|pass[ _-]?code|cv[cv]|2fa|mfa|one[ -]time(?: code| password)?|"
                    + "(?:verification|security|auth(?:entication|orization)?|sms|log[ -]?in|sign[ -]?in)[\\s_-]+code|"
                    + "(?:credit|debit) card|card number)(?!\\p{L})";
    // Explicit code labels are withheld even when the value is alphabetic, rather than requiring a digit.
    private static final Pattern LABELED_CODE = Pattern.compile(SECRET_LABEL, Pattern.CASE_INSENSITIVE);
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?:\\b(?:password|passphrase|(?:access[ _-]|refresh[ _-]|id[ _-]|session[ _-])?token|"
                    + "api[ _-]?key)\\s*[:=]\\s*\\S+|"
                    + "(?:https?:)?//[^/\\s?]+@)", Pattern.CASE_INSENSITIVE);

    private NativeSearchPolicy() {}

    static boolean mayReadPersonalSources(boolean browserEnabled, BooleanSupplier personalProcess) {
        return browserEnabled && personalProcess.getAsBoolean();
    }

    static boolean maySuggest(boolean personal, boolean settingEnabled, String query) {
        return personal && settingEnabled && !query.codePoints().allMatch(Character::isWhitespace) && !looksLikeSecret(query);
    }

    static boolean suggestionsEnabled(Object value) {
        return value == null || Boolean.TRUE.equals(value) || Integer.valueOf(1).equals(value)
                || "1".equals(value) || "on".equals(value) || "true".equals(value);
    }

    static boolean suggestionsEnabled(Object settingsValue, Object chromeValue) {
        // B28 and B32 currently publish different storage keys. Either explicit opt-out wins.
        return suggestionsEnabled(settingsValue) && (chromeValue == null || suggestionsEnabled(chromeValue));
    }

    private static boolean looksLikeSecret(String query) {
        String checked = FORMATTING.matcher(Normalizer.normalize(query, Normalizer.Form.NFKC)).replaceAll("");
        return LONG_DIGITS.matcher(checked).find() || NUMERIC_CODE.matcher(checked).matches()
                || GROUPED_NUMBER.matcher(checked).find() || LABELED_CODE.matcher(checked).find()
                || CREDENTIAL.matcher(checked).find();
    }

    static URI suggestionUri(boolean personal, boolean settingEnabled, String engine, String query) {
        if (!maySuggest(personal, settingEnabled, query)) return null;
        // Public OpenSearch-style endpoints. A custom search URL does not declare a suggestions endpoint.
        String endpoint = switch (engine) {
            case "GOOGLE" -> "https://www.google.com/complete/search?client=firefox&q=";
            case "DUCKDUCKGO" -> "https://ac.duckduckgo.com/ac/?type=list&q=";
            case "BING" -> "https://www.bing.com/osjson.aspx?form=OSDJAS&query=";
            case "BRAVE" -> "https://search.brave.com/api/suggest?rich=false&q=";
            case "ECOSIA" -> "https://ac.ecosia.org/autocomplete?type=list&q=";
            case "STARTPAGE" -> "https://www.startpage.com/osuggestions?q=";
            default -> null;
        };
        if (endpoint == null) return null;
        try {
            return URI.create(endpoint + URLEncoder.encode(query, StandardCharsets.UTF_8.name()));
        } catch (UnsupportedEncodingException unavailable) {
            throw new AssertionError(unavailable);
        }
    }
}
