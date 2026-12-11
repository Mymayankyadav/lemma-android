package io.github.mymayankyadav.lemma.gateway;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Admission contract from Core contracts/v2/browser-view-step.schema.json. */
final class BrowserViewSteps {
    private static final Pattern ELEMENT = Pattern.compile("pm:[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    // ECMAScript \s as used by the schema. Java's default \s has different Unicode membership.
    private static final String SPACES = "\\x09-\\x0d \\xa0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff";
    private static final String SPACE = "[" + SPACES + "]";
    private static final String NON_SPACE = "[^" + SPACES + "]";
    private static final Pattern UNSAFE_LABEL = Pattern.compile(
            "[<>\\x60\\x00-\\x1f\\x7f-\\x9f\\u202a-\\u202e\\u2066-\\u2069]|[A-Za-z][A-Za-z0-9+.-]*://"
            + "|(?:^|" + SPACE + ")//(?=" + NON_SPACE + ")"
            + "|(?:[Hh][Tt][Tt][Pp][Ss]?|[Ff][Tt][Pp]|[Ff][Ii][Ll][Ee]|[Ww][Ss][Ss]?|[Mm][Aa][Ii][Ll][Tt][Oo]"
            + "|[Tt][Ee][Ll]|[Ss][Mm][Ss]|[Dd][Aa][Tt][Aa]|[Jj][Aa][Vv][Aa][Ss][Cc][Rr][Ii][Pp][Tt]"
            + "|[Bb][Ll][Oo][Bb]|[Aa][Bb][Oo][Uu][Tt]):(?=" + NON_SPACE + ")"
            + "|(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+(?:[A-Za-z]{2,63}|[Xx][Nn]--[A-Za-z0-9-]+)(?![A-Za-z0-9-])"
            + "|(?:^|[^0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])|\\[[^\\]]+\\]" + SPACE + "*(?:\\(|\\[)"
            + "|&(?:#[0-9]+|#[Xx][0-9A-Fa-f]+|[A-Za-z][A-Za-z0-9]+);|\\*\\*[^*]+\\*\\*|__[^_]+__|~~[^~]+~~"
            + "|(?:^|" + SPACE + ")(?:\\*[^*]+\\*|_[^_]+_)(?=" + SPACE + "|[.,!?]|\\z)"
            + "|^(?:#{1,6}|[-*+])" + SPACE);

    private BrowserViewSteps() {}

    static boolean validArgs(JSONObject args) {
        return args != null && args.length() == 1
                && array(args.opt("steps"), 1, 5, BrowserViewSteps::step);
    }

    private static boolean step(Object value) {
        if (!(value instanceof JSONObject step) || !(step.opt("kind") instanceof String kind)) return false;
        return switch (kind) {
            case "say" -> only(step, "kind", "text", "refs") && text(step.opt("text"), 1, 4000)
                    && (!step.has("refs") || array(step.opt("refs"), 0, Integer.MAX_VALUE, BrowserViewSteps::reference));
            case "annotate" -> step.length() == 2 && array(step.opt("marks"), 1, 12, BrowserViewSteps::mark);
            case "clear_marks" -> step.length() == 1;
            case "highlight", "dim", "hide" -> only(step, "kind", "element_ids", "reason")
                    && array(step.opt("element_ids"), 0, 50, BrowserViewSteps::element)
                    && (!step.has("reason") || text(step.opt("reason"), 0, 80));
            case "scroll_to" -> step.length() == 2 && element(step.opt("element_id"));
            default -> false;
        };
    }

    private static boolean reference(Object value) {
        return value instanceof JSONObject ref && only(ref, "n", "element_id", "quote")
                && integer(ref.opt("n"), 1) && element(ref.opt("element_id"))
                && (!ref.has("quote") || text(ref.opt("quote"), 0, 200));
    }

    private static boolean mark(Object value) {
        if (!(value instanceof JSONObject mark) || !(mark.opt("type") instanceof String type)
                || !only(mark, "type", "target", "n", "label") || !target(mark.optJSONObject("target"))) return false;
        if (mark.has("n") && !integer(mark.opt("n"), 1)) return false;
        if (mark.has("label") && (!text(mark.opt("label"), 1, 80)
                || UNSAFE_LABEL.matcher((String) mark.opt("label")).find())) return false;
        return switch (type) {
            case "box", "underline", "arrow" -> true;
            case "pin" -> mark.has("n");
            case "label" -> mark.has("label");
            default -> false;
        };
    }

    private static boolean target(JSONObject target) {
        if (target == null) return false;
        if (target.has("element_id")) return target.length() == 1 && element(target.opt("element_id"));
        JSONObject rect = target.optJSONObject("rect");
        return target.length() == 2 && target.opt("capture_id") instanceof String id && UUID.matcher(id).matches()
                && rect != null && rect.length() == 4 && integer(rect.opt("x"), 0) && integer(rect.opt("y"), 0)
                && integer(rect.opt("w"), 0) && integer(rect.opt("h"), 0);
    }

    private static boolean integer(Object value, int minimum) {
        if (!(value instanceof Number number)) return false;
        // JSON Schema accepts mathematically integral numbers, including decimal and exponent notation.
        try {
            return new BigDecimal(number.toString()).intValueExact() >= minimum;
        } catch (NumberFormatException | ArithmeticException invalid) {
            return false;
        }
    }

    private static boolean element(Object value) {
        return value instanceof String id && ELEMENT.matcher(id).matches();
    }

    private static boolean text(Object value, int minimum, int maximum) {
        if (!(value instanceof String string)) return false;
        int count = string.codePointCount(0, string.length());
        return count >= minimum && count <= maximum;
    }

    private static boolean array(Object value, int minimum, int maximum, Predicate<Object> accepts) {
        if (!(value instanceof JSONArray values) || values.length() < minimum || values.length() > maximum) return false;
        for (int i = 0; i < values.length(); i++) {
            if (!accepts.test(values.opt(i))) return false;
        }
        return true;
    }

    private static boolean only(JSONObject object, String... allowed) {
        var fields = Arrays.asList(allowed);
        var keys = object.keys();
        while (keys.hasNext()) {
            if (!fields.contains(keys.next())) return false;
        }
        return true;
    }
}
