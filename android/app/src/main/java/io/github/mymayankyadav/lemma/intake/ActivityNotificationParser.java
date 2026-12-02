package io.github.mymayankyadav.lemma.intake;

import java.util.regex.Pattern;

/** Classifies explicit order updates and returns only the provider, event kind and time. */
public final class ActivityNotificationParser {
    public enum Provider { ZEPTO, BLINKIT, SWIGGY, ZOMATO, AMAZON, FLIPKART }

    public enum Kind {
        ORDER_CONFIRMED("order (?:(?:is |has been )?confirmed|(?:has been )?placed)"),
        SHIPPED("(?:order|package|parcel) (?:has been )?shipped"),
        OUT_FOR_DELIVERY("(?:order|package|parcel) (?:is )?(?:out for delivery|on the way)"),
        DELIVERED("(?:order|package|parcel) (?:has been )?delivered");

        private final Pattern heading;

        Kind(String heading) {
            this.heading = Pattern.compile("(?:your )?" + heading + "[.!]?", Pattern.CASE_INSENSITIVE);
        }
    }

    public record Event(Provider provider, Kind kind, long postedAt) {}

    private ActivityNotificationParser() {}

    static Provider providerFor(String packageName) {
        if (packageName == null) return null;
        return switch (packageName) {
            case "com.zeptoconsumerapp" -> Provider.ZEPTO;
            case "com.grofers.customerapp" -> Provider.BLINKIT;
            case "in.swiggy.android" -> Provider.SWIGGY;
            case "com.application.zomato" -> Provider.ZOMATO;
            case "in.amazon.mShop.android.shopping" -> Provider.AMAZON;
            case "com.flipkart.android" -> Provider.FLIPKART;
            default -> null;
        };
    }

    static Event parse(Provider provider, long postedAt, String... fields) {
        Kind detected = null;
        for (String field : fields) {
            for (Kind kind : Kind.values()) {
                if (!kind.heading.matcher(field).matches()) continue;
                if (detected != null && detected != kind) return null;
                detected = kind;
                break;
            }
        }
        return detected == null ? null : new Event(provider, detected, postedAt);
    }
}
