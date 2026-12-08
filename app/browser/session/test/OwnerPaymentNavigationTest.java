package org.lemma.browser.core;

import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;

public final class OwnerPaymentNavigationTest {
    public static void main(String[] args) throws Exception {
        var merchant = URI.create("https://merchant.fixture.invalid/checkout");
        var checkout = URI.create("https://gateway.fixture.invalid/pay?id=fixture");
        var ticket = new OwnerPaymentNavigation();
        var current = new AtomicBoolean(true);
        check(!ticket.permits(checkout), "A pending payment alone cannot admit a different origin");
        ticket.during(checkout, current::get, () -> {
            check(ticket.permits(checkout), "B24's exact owner navigation must pass the host origin fence");
            check(ticket.permits(URI.create(checkout + "#confirm")), "A fragment does not change B24's destination");
            check(!ticket.permits(merchant), "The admission must not turn into a general navigation permission");
            check(!ticket.permits(URI.create("https://gateway.fixture.invalid/pay?id=other")), "The exact path and query stay bound");
            current.set(false);
            check(!ticket.permits(checkout), "Stop must revoke a navigation during its native delegate call");
            return true;
        });
        current.set(true);
        var insecure = URI.create("http://gateway.fixture.invalid/pay?id=fixture");
        ticket.during(insecure, current::get, () -> {
            check(!ticket.permits(insecure), "An owner tap must never bypass HTTPS admission");
            return true;
        });
        ticket.during(checkout, current::get, () -> {
            ticket.during(insecure, current::get, () -> {
                check(!ticket.permits(insecure) && !ticket.permits(checkout), "An insecure nested navigation must receive no ticket");
                return true;
            });
            check(ticket.permits(checkout), "The outer HTTPS admission remains scoped to its delegate");
            return true;
        });
        check(!ticket.permits(checkout), "The admission cannot be replayed after delegate return");
        try {
            ticket.during(checkout, current::get, () -> { throw new IllegalStateException("fixture"); });
        } catch (IllegalStateException expected) {}
        check(!ticket.permits(checkout), "An exception must retire the admission");
        System.out.println("A19_OWNER_PAYMENT_NAVIGATION_PASS");
    }

    private static void check(boolean result, String message) { if (!result) throw new AssertionError(message); }
}
