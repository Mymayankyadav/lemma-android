package org.lemma.browser.core;

import java.net.URI;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** A synchronous host admission for the exact navigation already proved by B24's physical-tap boundary. */
public final class OwnerPaymentNavigation {
    private record Ticket(URI destination, BooleanSupplier current) {}
    private final ThreadLocal<Ticket> checking = new ThreadLocal<>();

    public <T> T during(URI destination, BooleanSupplier current, Supplier<T> navigation) {
        Ticket previous = checking.get();
        if (secure(destination)) checking.set(new Ticket(withoutFragment(destination), current));
        else checking.remove();
        try {
            return navigation.get();
        } finally {
            if (previous == null) checking.remove(); else checking.set(previous);
        }
    }

    public boolean permits(URI destination) {
        Ticket ticket = checking.get();
        return ticket != null && secure(destination) && ticket.destination().equals(withoutFragment(destination))
                && ticket.current().getAsBoolean();
    }

    private static boolean secure(URI value) {
        return value != null && "https".equals(value.getScheme()) && value.getHost() != null
                && value.getRawUserInfo() == null;
    }

    private static URI withoutFragment(URI value) {
        String ascii = value.toASCIIString();
        int fragment = ascii.indexOf('#');
        return fragment < 0 ? value : URI.create(ascii.substring(0, fragment));
    }
}
