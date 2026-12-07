package io.github.mymayankyadav.lemma.gateway.keys;

public final class SiteGrantPromptFocusTest {
    public static void main(String[] arguments) {
        keyPreparationHasNoPromptOwnership();
        launchedPromptMustTakeFocusWithinTheTransition();
        authenticationOnlyRetainsOwnershipUntilBrowserFocusReturns();
        cancellationAndLateFocusCannotResumeSigning();
        System.out.println("A20 native prompt focus tests passed (4)");
    }

    private static void keyPreparationHasNoPromptOwnership() {
        var focus = new SiteGrantPromptFocus();
        check(!focus.ownsLostFocus(0) && !focus.authenticated(false, 0) && !focus.awaitingReturn(),
                "Key preparation claimed an unrelated focus loss");
    }

    private static void launchedPromptMustTakeFocusWithinTheTransition() {
        var focus = new SiteGrantPromptFocus();
        focus.launched(100);
        check(!focus.ownsLostFocus(1_100), "Late focus loss was attributed to a launched prompt");
        focus.launched(2_000);
        check(focus.ownsLostFocus(2_999) && focus.ownsLostFocus(50_000),
                "A launched prompt lost ownership while authenticating");
        check(focus.browserFocused(50_001) && !focus.ownsLostFocus(50_002),
                "A new window reused a prompt's previous focus transfer");
    }

    private static void authenticationOnlyRetainsOwnershipUntilBrowserFocusReturns() {
        var focus = new SiteGrantPromptFocus();
        focus.launched(100);
        check(focus.ownsLostFocus(500) && focus.authenticated(false, 10_000), "The A5 prompt could not authenticate");
        check(focus.awaitingReturn() && focus.ownsLostFocus(10_999), "A5 released focus before the browser returned");
        check(focus.browserFocused(10_999) && !focus.awaitingReturn() && !focus.ownsLostFocus(10_999),
                "A18 preparation took ownership from the finished A5 prompt");
        focus.launched(11_000);
        check(focus.authenticated(true, 11_100) && !focus.ownsLostFocus(11_100),
                "The second proof left focus ownership with an already-focused browser");
    }

    private static void cancellationAndLateFocusCannotResumeSigning() {
        var focus = new SiteGrantPromptFocus();
        focus.launched(100);
        check(focus.ownsLostFocus(200) && focus.authenticated(false, 500), "The prompt did not enter its return window");
        check(focus.returnExpired(1_500) && !focus.ownsLostFocus(1_500) && !focus.browserFocused(1_500),
                "A focus return at the deadline could resume native signing");
        focus.clear();
        check(!focus.ownsLostFocus(2_000) && !focus.authenticated(false, 2_000),
                "A retired prompt kept ownership after cancellation");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
