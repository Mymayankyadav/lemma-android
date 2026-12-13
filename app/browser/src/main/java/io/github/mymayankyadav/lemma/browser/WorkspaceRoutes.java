package io.github.mymayankyadav.lemma.browser;

/**
 * A33 (B43): where the v12 tablet rail's rows open in the web workspace. The kit names a row (today, study, calendar,
 * life, progress); this maps it to the workspace route the app already uses for the same screen (the core
 * `deviceCommands` table: Today `/`, Study `/projects`, Calendar `/calendar`, Progress `/insights`; Life `/life`) and
 * builds the App Link that MainActivity hands to the web router, as Links.intent does for notifications and shortcuts.
 */
final class WorkspaceRoutes {
    static final String ORIGIN = "https://mymayankyadav.github.io/lemma/";

    private WorkspaceRoutes() {}

    /** The workspace route for a rail row, or null for a name the rail does not have. */
    static String route(String row) {
        if (row == null) return null;
        return switch (row) {
            case "today" -> "/";
            case "study" -> "/projects";
            case "calendar" -> "/calendar";
            case "life" -> "/life";
            case "progress" -> "/insights";
            default -> null;
        };
    }

    /** The App Link for a rail row, or null for a name the rail does not have. */
    static String url(String row) {
        String route = route(row);
        return route == null ? null : ORIGIN + "#" + route;
    }
}
