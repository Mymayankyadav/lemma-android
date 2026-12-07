package io.github.mymayankyadav.lemma.browser.session;

import java.util.concurrent.atomic.AtomicBoolean;

public final class TrustedBrowserPromptTest {
    public static void main(String[] args) throws Exception {
        Object first = new Object();
        Object second = new Object();
        var focused = new AtomicBoolean(false);
        check(!TrustedBrowserPrompt.ownsFocus(first));
        var old = TrustedBrowserPrompt.register(first, focused::get);
        check(!TrustedBrowserPrompt.ownsFocus(first));
        focused.set(true);
        check(TrustedBrowserPrompt.ownsFocus(first));
        check(!TrustedBrowserPrompt.ownsFocus(second));
        focused.set(false);
        check(!TrustedBrowserPrompt.ownsFocus(first));
        var current = TrustedBrowserPrompt.register(first, () -> true);
        old.close();
        check(TrustedBrowserPrompt.ownsFocus(first));
        current.close();
        check(!TrustedBrowserPrompt.ownsFocus(first));
        try (var failed = TrustedBrowserPrompt.register(first, () -> { throw new IllegalStateException("fixture"); })) {
            check(!TrustedBrowserPrompt.ownsFocus(first));
        }
        check(!TrustedBrowserPrompt.ownsFocus(first));
        System.out.println("A19_TRUSTED_PROMPT_PASS 9 checks");
    }
    private static void check(boolean value) { if (!value) throw new AssertionError("Incorrect prompt ownership"); }
}
