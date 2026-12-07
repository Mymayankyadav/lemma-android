package io.github.mymayankyadav.lemma.browser.securefill;

import org.json.JSONObject;

public final class MaskedFillTargetTest {
    public static void main(String[] args) throws Exception {
        // These are B23 secure-input.js's actual public shapes, including its retained fixed mask.
        for (String role : new String[]{"textbox", "spinbutton"}) {
            for (String kind : new String[]{"code", "password"}) {
                var row = new JSONObject().put("ref", "e4").put("role", role).put("value", "••••")
                        .put("name", kind.equals("code") ? "One-time code" : "Password field");
                String recognized = MaskedFillTarget.kind(row);
                check(kind.equals(recognized), "B23 masked field must remain a command target");
                check(MaskedFillTarget.allowsCommand(recognized, "secure_fill", kind), "Matching secure fill is permitted");
                check(!MaskedFillTarget.allowsCommand(recognized, "secure_fill", kind.equals("code") ? "password" : "code"),
                        "A changed fill kind is refused before browser dispatch");
                for (String operation : new String[]{"fill_text", "select", "click", "navigate"}) {
                    check(!MaskedFillTarget.allowsCommand(recognized, operation, null), "A secret field accepts only secure fill");
                }
                row.put("value", "fixture private value");
                check(MaskedFillTarget.kind(row) == null, "An unmasked value is never projected as a secure target");
                row.remove("value");
                check(MaskedFillTarget.kind(row) == null, "A page-controlled label alone is not a masked target");
            }
        }
        check(!MaskedFillTarget.allowsCommand(null, "secure_fill", "code"), "An ordinary field cannot claim secure-fill identity");
        check(MaskedFillTarget.allowsCommand(null, "fill_text", null), "Ordinary text retains its existing behavior");
        System.out.println("A19_MASKED_TARGET_PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
