package io.github.mymayankyadav.lemma.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Test;

/** A52: where a link opens, how Lemma's own link reaches the browser, and that no build that ships starts in Private. */
public final class BrowserLinksTest {
    private static final String PAGE = "https://example.invalid/lesson";

    @Test
    public void onlyALinkFromAnotherAppOpensPrivateAndOnlyWithTheSwitchOn() {
        for (int android : new int[] {26, 28, 29, 36}) {
            assertEquals("Android API " + android, android >= 29, BrowserLinks.opensPrivate(true, android, false));
            assertFalse("Own link, API " + android, BrowserLinks.opensPrivate(true, android, true));
            assertFalse("Switch off, API " + android, BrowserLinks.opensPrivate(false, android, false));
            assertFalse("Switch off, own link, API " + android, BrowserLinks.opensPrivate(false, android, true));
        }
    }

    @Test
    public void anOwnLinkOpensOnceAndOnlySoonAfterTheTap() {
        BrowserLinks.keepOwn(PAGE, 5_000);
        assertEquals(PAGE, BrowserLinks.takeOwn(5_000 + BrowserLinks.OWN_LINK_MS - 1));
        assertNull(BrowserLinks.takeOwn(5_001));
        BrowserLinks.keepOwn(PAGE, 5_000);
        assertNull(BrowserLinks.takeOwn(5_000 + BrowserLinks.OWN_LINK_MS));
        assertNull("An old link must not come back", BrowserLinks.takeOwn(5_001));
    }

    @Test
    public void noBuildThatShipsStartsWithPrivateTabs() throws Exception {
        assertFalse(BuildConfig.NEW_TABS_PRIVATE);
        // One value for every build type and flavour. A preview changes this line in its own copy of the source.
        Path checkout = Path.of(System.getProperty("lemma.checkout"));
        List<String> values = Files.readAllLines(checkout.resolve("app/browser/build.gradle")).stream()
            .map(String::trim).filter(line -> line.contains("NEW_TABS_PRIVATE")).collect(Collectors.toList());
        assertEquals(List.of("buildConfigField 'boolean', 'NEW_TABS_PRIVATE', 'false'"), values);
        for (String other : new String[] {"android/app/build.gradle", "android/build.gradle"}) {
            assertTrue(other, Files.readAllLines(checkout.resolve(other)).stream().noneMatch(line -> line.contains("NEW_TABS_PRIVATE")));
        }
    }
}
