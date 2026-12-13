package io.github.mymayankyadav.lemma.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** A33 (B43): each v12 rail row opens its workspace route, and anything else opens nothing. */
public final class WorkspaceRoutesTest {
    @Test
    public void everyRailRowHasItsRoute() {
        assertEquals("/", WorkspaceRoutes.route("today"));
        assertEquals("/projects", WorkspaceRoutes.route("study"));
        assertEquals("/calendar", WorkspaceRoutes.route("calendar"));
        assertEquals("/life", WorkspaceRoutes.route("life"));
        assertEquals("/insights", WorkspaceRoutes.route("progress"));
    }

    @Test
    public void rowsOpenTheAppLinkTheWorkspaceRouterReads() {
        assertEquals("https://mymayankyadav.github.io/lemma/#/calendar", WorkspaceRoutes.url("calendar"));
        assertEquals("https://mymayankyadav.github.io/lemma/#/", WorkspaceRoutes.url("today"));
    }

    @Test
    public void aNameTheRailDoesNotHaveOpensNothing() {
        assertNull(WorkspaceRoutes.url(null));
        assertNull(WorkspaceRoutes.url(""));
        assertNull(WorkspaceRoutes.url("/calendar"));
        assertNull(WorkspaceRoutes.url("Calendar"));
        assertNull(WorkspaceRoutes.url("https://example.com/"));
    }
}
