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
        var visible = new AtomicBoolean(true);
        var priorForeground = TrustedBrowserPrompt.registerForeground(first, visible::get);
        check(TrustedBrowserPrompt.hostForeground(first));
        check(!TrustedBrowserPrompt.hostForeground(second));
        check(!TrustedBrowserPrompt.ownsFocus(first));
        visible.set(false);
        check(!TrustedBrowserPrompt.hostForeground(first));
        var replacement = TrustedBrowserPrompt.registerForeground(first, () -> true);
        priorForeground.run();
        check(TrustedBrowserPrompt.hostForeground(first));
        replacement.run();
        check(!TrustedBrowserPrompt.hostForeground(first));
        var broken = TrustedBrowserPrompt.registerForeground(first, () -> { throw new IllegalStateException("fixture"); });
        check(!TrustedBrowserPrompt.hostForeground(first));
        broken.run();
        System.out.println("A19_TRUSTED_PROMPT_PASS 16 checks");
    }
    private static void check(boolean value) { if (!value) throw new AssertionError("Incorrect prompt ownership"); }
}
