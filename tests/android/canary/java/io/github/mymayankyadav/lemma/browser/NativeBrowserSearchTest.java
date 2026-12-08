package io.github.mymayankyadav.lemma.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class NativeBrowserSearchTest {
    @Test
    public void localSearchRequiresThePersonalProcessBeforeReadingAnySource() {
        assertFalse(NativeSearchPolicy.mayReadPersonalSources(true, () -> false));
        assertFalse(NativeSearchPolicy.mayReadPersonalSources(false, () -> {
            throw new AssertionError("The disabled feature should not inspect the browser process");
        }));
        assertTrue(NativeSearchPolicy.mayReadPersonalSources(true, () -> true));
    }

    @Test
    public void privateOrDisabledSuggestionsCannotConstructARequest() {
        assertNull(NativeSearchPolicy.suggestionUri(false, true, "GOOGLE", "garden"));
        for (Object saved : new Object[] {false, 0, "0", "false", "off", "invalid"}) {
            boolean enabled = NativeSearchPolicy.suggestionsEnabled(saved);
            assertFalse(enabled);
            assertNull(NativeSearchPolicy.suggestionUri(true, enabled, "GOOGLE", "garden"));
        }
        assertTrue(NativeSearchPolicy.suggestionsEnabled(null));
        assertTrue(NativeSearchPolicy.suggestionsEnabled(true));
        assertFalse(NativeSearchPolicy.suggestionsEnabled(true, false));
        assertFalse(NativeSearchPolicy.suggestionsEnabled(false, true));
        assertFalse(NativeSearchPolicy.suggestionsEnabled(null, false));
        assertTrue(NativeSearchPolicy.suggestionsEnabled(true, true));
        assertTrue(NativeSearchPolicy.suggestionsEnabled(true, null));
    }

    @Test
    public void cardOtpAndCredentialPatternsCannotConstructARequest() {
        for (String secret : new String[] {
                "OTP 1234", "OTP1234", "Use 123456 to sign in", "1111 2222-3333 4444", "١٢٣-٤٥٦",
                "１２３\u200b４５６", "Verification code: 12 34", "card number is 1234",
                "pin 123", "https://person:test@example.test/", "token=fixture-token",
                "123 456 7890", "1234", " "}) {
            assertNull(secret, NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", secret));
        }
        assertNotNull(NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", "gardening indoors"));
    }

    @Test
    public void shortLoginAndMultilineVerificationCodesCannotConstructARequest() {
        for (String secret : new String[] {"Your login code is 1234", "Verification code:\n1234",
                "Your sign-in code is 12 34", "Login\ncode:\n1234"}) {
            assertNull(secret, NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", secret));
        }
        assertNotNull(NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", "how login codes work"));
    }

    @Test
    public void codesBeforeLabelsAndEmbeddedDigitRunsCannotConstructARequest() {
        for (String secret : new String[] {"1234 is your verification code", "1234 is your OTP",
                "Use 12345 to sign in", "12 34 is your code", "١٢-٣٤ is your login code", "123 is the CVV",
                "12 is the PIN", "plants for 2026"}) {
            assertNull(secret, NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", secret));
        }
        // As in B28, four-digit years are deliberately suppressed along with possible verification codes.
        assertNotNull(NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", "three indoor plants"));
    }

    @Test
    public void explicitlyLabeledAlphabeticCodesCannotConstructARequest() {
        for (String secret : new String[] {"OTP: KQZMND", "Your OTP is KQZMND", "KQZMND is your OTP",
                "Verification code:\nKQZMND", "PIN=QKZ", "passcode: ALPHABET", "Verification-code: KQZMND",
                "Your SMS code is QKZ", "pass code: ALPHABET", "Authorization code: QKZ"}) {
            assertNull(secret, NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", secret));
        }
    }

    @Test
    public void pastedTokenParametersCannotConstructARequest() {
        for (String query : new String[] {"https://example.test/callback#access_token=fixtureword",
                "https://example.test/callback?id_token=fixtureid", "refresh_token=fixturerefresh",
                "session-token: fixturesession"}) {
            assertNull(query, NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", query));
        }
        assertNotNull(NativeSearchPolicy.suggestionUri(true, true, "GOOGLE", "how verification codes work"));
    }

    @Test
    public void selectedEngineReceivesExactlyTheEncodedQuery() {
        var hosts = Map.of("GOOGLE", "www.google.com", "DUCKDUCKGO", "ac.duckduckgo.com",
                "BING", "www.bing.com", "BRAVE", "search.brave.com", "ECOSIA", "ac.ecosia.org",
                "STARTPAGE", "www.startpage.com");
        for (var engine : hosts.entrySet()) {
            var uri = NativeSearchPolicy.suggestionUri(true, true, engine.getKey(), "café & plants=#");
            assertEquals("https", uri.getScheme());
            assertEquals(engine.getValue(), uri.getHost());
            String key = engine.getKey().equals("BING") ? "query" : "q";
            assertTrue(uri.getRawQuery().endsWith(key + "=caf%C3%A9+%26+plants%3D%23"));
            if (engine.getKey().equals("BRAVE")) assertTrue(uri.getRawQuery().startsWith("rich=false&"));
            assertNull(uri.getRawFragment());
        }
        assertNull(NativeSearchPolicy.suggestionUri(true, true, "CUSTOM:https://example.test/?q=%s", "garden"));
    }

    @Test
    public void deadlinesIncludeWaitingAndCanOnlyDeliverOnce() {
        for (int milliseconds : new int[] {50, 300}) {
            var clock = new AtomicLong(1_000);
            var budget = new BrowserSearchBudget(clock::get, milliseconds);
            assertEquals(1_000 + milliseconds, budget.deadline());
            clock.addAndGet(milliseconds - 1L);
            assertEquals(1, budget.remainingMillis());
            assertTrue(budget.canWork());
            clock.incrementAndGet();
            assertFalse(budget.canWork());
            assertEquals(0, budget.remainingMillis());
            assertTrue(budget.finish());
            assertFalse(budget.finish());
        }
        var completed = new BrowserSearchBudget(() -> 1_000, 50);
        assertTrue(completed.finish());
        assertFalse(completed.canWork());
    }
}
