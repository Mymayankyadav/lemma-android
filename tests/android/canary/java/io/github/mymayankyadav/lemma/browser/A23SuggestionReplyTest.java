package io.github.mymayankyadav.lemma.browser;

import static org.junit.Assert.assertEquals;

import java.util.List;
import org.junit.Test;

public final class A23SuggestionReplyTest {
    @Test public void readsBothPublishedEngineResponseShapes() {
        assertEquals(List.of("garden ideas", "garden plants"), A23BrowserKitAdapter.parseSuggestions(
            "[\"garden\",[\"garden ideas\",\"garden plants\"]]", 10));
        assertEquals(List.of("garden ideas", "garden plants"), A23BrowserKitAdapter.parseSuggestions(
            "[{\"phrase\":\"garden ideas\"},{\"phrase\":\"garden plants\"}]", 10));
    }

    @Test public void limitsDistinctPlainStringsAndRejectsMalformedRows() {
        assertEquals(List.of("garden ideas", "plants"), A23BrowserKitAdapter.parseSuggestions(
            "[\"garden\",[null,4,{\"phrase\":\"wrong shape\"},\" garden ideas \",\"garden ideas\",\"\",\"bad\\nrow\",\"plants\",\"extra\"]]", 2));
        assertEquals(List.of("plants"), A23BrowserKitAdapter.parseSuggestions(
            "[{\"phrase\":false},{\"phrase\":\"" + "x".repeat(513) + "\"},{\"phrase\":\"plants\"}]", 10));
        assertEquals(List.of(), A23BrowserKitAdapter.parseSuggestions("[\"garden\",[\"plants\"]]", 0));
    }
}
