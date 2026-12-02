package io.github.mymayankyadav.lemma.intake;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import io.github.mymayankyadav.lemma.MoneyNotificationListener;
import io.github.mymayankyadav.lemma.intake.ActivityNotificationParser.Event;
import io.github.mymayankyadav.lemma.intake.ActivityNotificationParser.Kind;
import io.github.mymayankyadav.lemma.intake.ActivityNotificationParser.Provider;
import io.github.mymayankyadav.lemma.intake.LemmaNotificationListener.Content;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class LemmaNotificationListenerTest {
    private static final String ZEPTO = "com.zeptoconsumerapp";
    private static final String PHONEPE = "com.phonepe.app";
    private static final long POSTED_AT = 1_800_000_000_000L;
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    @Test public void recognizesSyntheticOrderEventsForTheSixScopedPackages() {
        assertEvent(ZEPTO, Provider.ZEPTO, Kind.ORDER_CONFIRMED, new Content("Order placed", null, null));
        assertEvent("com.grofers.customerapp", Provider.BLINKIT, Kind.ORDER_CONFIRMED,
            new Content("Blinkit", "Your order is confirmed", "Your order has been confirmed."));
        assertEvent("in.swiggy.android", Provider.SWIGGY, Kind.OUT_FOR_DELIVERY,
            new Content("Your order is on the way!", null, null));
        assertEvent("com.application.zomato", Provider.ZOMATO, Kind.DELIVERED,
            new Content("Order delivered", null, null));
        assertEvent("in.amazon.mShop.android.shopping", Provider.AMAZON, Kind.SHIPPED,
            new Content("Amazon", null, "Your package has been shipped"));
        assertEvent("com.flipkart.android", Provider.FLIPKART, Kind.OUT_FOR_DELIVERY,
            new Content("Your order is out for delivery", null, null));
    }

    @Test public void lifeOffAndIneligiblePackagesDoNotOpenContent() {
        assertNull(LemmaNotificationListener.route(ZEPTO, POSTED_AT, () -> false,
            LemmaNotificationListenerTest::unexpected, (consent, text) -> unexpected(),
            LemmaNotificationListenerTest::unexpected));
        assertNull(LemmaNotificationListener.route(ZEPTO + ".test", POSTED_AT,
            LemmaNotificationListenerTest::unexpected, LemmaNotificationListenerTest::unexpected,
            (consent, text) -> unexpected(), LemmaNotificationListenerTest::unexpected));
        assertNull(LemmaNotificationListener.route(null, POSTED_AT,
            LemmaNotificationListenerTest::unexpected, LemmaNotificationListenerTest::unexpected,
            (consent, text) -> unexpected(), LemmaNotificationListenerTest::unexpected));
    }

    @Test public void moneyConsentIsCapturedBeforeOpeningContentAndLifeDoesNotBypassIt() {
        assertNull(LemmaNotificationListener.route(PHONEPE, POSTED_AT, LemmaNotificationListenerTest::unexpected,
            () -> null, (consent, text) -> unexpected(), LemmaNotificationListenerTest::unexpected));

        Object consent = new Object();
        List<String> calls = new ArrayList<>();
        assertNull(LemmaNotificationListener.route(PHONEPE, POSTED_AT, LemmaNotificationListenerTest::unexpected,
            () -> {
                calls.add("consent");
                return consent;
            }, (captured, text) -> {
                assertSame(consent, captured);
                assertEquals("Synthetic Title Expanded Body", text);
                calls.add("receive");
            }, () -> {
                calls.add("read");
                return new Content("Synthetic Title", "Short Body", "Expanded Body");
            }));
        assertEquals(List.of("consent", "read", "receive"), calls);
        assertNull(LemmaNotificationListener.route(PHONEPE, POSTED_AT, () -> false, () -> consent,
            (captured, text) -> assertEquals(" Short Body", text), () -> new Content(null, "Short Body", null)));
    }

    @Test public void discardsCredentialsEvenWhenAnotherFieldIsAnOrderEvent() {
        for (String secret : List.of(
                "Your OTP is 123456", "Never share your one-time code", "Sign-in from a new device",
                "New log in detected", "Someone logged in", "Unrecognized sign\u2011in",
                "Use 123456 to continue", "Delivery O.T.P.: 123456",
                "ＯＴＰ １２３４５６", "OT\u200BP 123456", "सत्यापन कोड १२३४५६", "123456")) {
            assertNull(secret, life(ZEPTO, new Content("Order confirmed", secret, "Order confirmed")));
            assertNull(secret, life(ZEPTO, new Content("Order confirmed", "Order confirmed", secret)));
        }
        assertNull(life(ZEPTO, new Content("Sign", "in", "Order confirmed")));
        assertNull(life(ZEPTO, new Content("OTP 123456", "Order delivered", null)));
        assertNull(life(ZEPTO, new Content("Password reset", "Order confirmed", null)));
    }

    @Test public void vetoesSignAndLogIntoWordingInEveryField() {
        for (String phrase : List.of(
                "You signed into your account.", "You logged into your account.",
                "Sign into your account.", "Log into your account.",
                "Someone is signing into your account.", "Someone is logging into your account.")) {
            assertNull(phrase, life(ZEPTO, new Content(phrase, "Order confirmed", null)));
            assertNull(phrase, life(ZEPTO, new Content("Order confirmed", phrase, "Synthetic update")));
            assertNull(phrase, life(ZEPTO, new Content("Order confirmed", "Synthetic update", phrase)));
        }
        assertNull(life(ZEPTO, new Content("You signed", "into your account", "Order confirmed")));
        assertEvent(ZEPTO, Provider.ZEPTO, Kind.ORDER_CONFIRMED,
            new Content("Synthetic shop", "Order confirmed", "Synthetic update"));
        assertEvent(ZEPTO, Provider.ZEPTO, Kind.ORDER_CONFIRMED,
            new Content("Synthetic shop", "Synthetic update", "Order confirmed"));
    }

    @Test public void rejectsPromotionsAmbiguousStatesAndOversizeContent() {
        assertNull(life(ZEPTO, new Content("Order now", "Discount on deliveries", null)));
        assertNull(life(ZEPTO, new Content("Your order has not been delivered", null, null)));
        assertNull(life(ZEPTO, new Content("Order delivered", "Order confirmed", null)));
        assertNull(life(ZEPTO, new Content("Order confirmed", "X".repeat(2049), null)));
        assertNull(life(ZEPTO, null));
    }

    @Test public void androidKeepsOneListenerComponentAndLifeDefaultsOff() throws Exception {
        Element manifest = readXml("android/app/src/main/AndroidManifest.xml");
        NodeList services = manifest.getElementsByTagName("service");
        int listeners = 0;
        for (int i = 0; i < services.getLength(); i++) {
            Element service = (Element) services.item(i);
            if (!handlesNotifications(service)) continue;
            listeners++;
            assertEquals(".MoneyNotificationListener", service.getAttributeNS(ANDROID_NS, "name"));
            assertEquals("io.github.mymayankyadav.lemma.MoneyNotificationListener",
                MoneyNotificationListener.class.getName());
            assertEquals("false", service.getAttributeNS(ANDROID_NS, "exported"));
            assertEquals("Lemma Money alerts", service.getAttributeNS(ANDROID_NS, "label"));
            assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
                service.getAttributeNS(ANDROID_NS, "permission"));
        }
        assertEquals(1, listeners);
        NodeList flags = readXml("android/app/src/main/res/values/life.xml").getElementsByTagName("bool");
        assertEquals(1, flags.getLength());
        Element life = (Element) flags.item(0);
        assertEquals("lemma_life_enabled", life.getAttribute("name"));
        assertEquals("false", life.getTextContent().trim());
    }

    private static boolean handlesNotifications(Element service) {
        NodeList actions = service.getElementsByTagName("action");
        for (int i = 0; i < actions.getLength(); i++) {
            Element action = (Element) actions.item(i);
            if ("android.service.notification.NotificationListenerService".equals(
                    action.getAttributeNS(ANDROID_NS, "name"))) return true;
        }
        return false;
    }

    private static Element readXml(String path) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder()
            .parse(Path.of(System.getProperty("lemma.checkout"), path).toFile()).getDocumentElement();
    }

    private static void assertEvent(String pkg, Provider provider, Kind kind, Content content) {
        assertEquals(new Event(provider, kind, POSTED_AT), life(pkg, content));
    }

    private static Event life(String pkg, Content content) {
        return LemmaNotificationListener.route(pkg, POSTED_AT, () -> true,
            LemmaNotificationListenerTest::unexpected, (consent, text) -> unexpected(), () -> content);
    }

    private static <T> T unexpected() {
        throw new AssertionError("Ineligible route accessed content or the other branch");
    }
}
