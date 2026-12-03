package io.github.mymayankyadav.lemma.canary;

import android.net.Uri;
import java.util.Set;

record AppearanceRequest(String mode, String family) {
    private static final String ROOT = AppearanceActivity.ORIGIN + "/lemma/";
    private static final Set<String> MODES = Set.of("auto", "day", "night");
    private static final Set<String> FAMILIES = Set.of("warm", "warm-oled", "catppuccin", "catppuccin-oled");

    static String document(String url) {
        if (url == null) return null;
        int fragment = url.indexOf('#');
        String root = fragment < 0 ? url : url.substring(0, fragment);
        return root.equals(ROOT + "?demo=1") || root.equals(ROOT + "index.html?demo=1") ? root : null;
    }

    static AppearanceRequest read(String message, Uri origin, boolean mainFrame, String url,
                                  String document, String generation) {
        if (document == null || generation == null || !mainFrame || origin == null
                || !AppearanceActivity.ORIGIN.equals(origin.toString()) || !document.equals(document(url))
                || !"/settings?section=appearance".equals(Uri.parse(url).getFragment())
                || message == null || message.length() > 64) return null;
        String[] fields = message.split("\\|", -1);
        if (fields.length != 4 || !"1".equals(fields[0]) || !generation.equals(fields[1])
                || !MODES.contains(fields[2]) || !FAMILIES.contains(fields[3])) return null;
        return new AppearanceRequest(fields[2], fields[3]);
    }
}
