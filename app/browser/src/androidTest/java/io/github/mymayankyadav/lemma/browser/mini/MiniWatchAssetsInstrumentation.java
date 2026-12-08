package io.github.mymayankyadav.lemma.browser.mini;

import android.content.res.AssetManager;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Checks Gecko's built-in extension inputs in the installed APK's merged AssetManager. */
final class MiniWatchAssetsInstrumentation {
    private static final String ROOT = "/lemma-view/";
    private static final Pattern SCRIPT_TAG = Pattern.compile("(?i)<script\\b[^>]*\\bsrc\\s*=\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern MODULE_IMPORT = Pattern.compile("(?m)^\\s*import\\s+(?:[^;\\r\\n]*?\\s+from\\s+)?['\"]([^'\"]+)['\"]");

    private MiniWatchAssetsInstrumentation() {}

    static void verify(AssetManager assets) throws IOException, JSONException {
        var manifest = new JSONObject(read(assets, ROOT + "manifest.json"));
        var pending = new ArrayDeque<String>();
        pending.add(relativeTo(ROOT, manifest.getJSONObject("background").getString("page")));
        JSONArray scripts = manifest.getJSONArray("content_scripts");
        for (int i = 0; i < scripts.length(); i++) {
            JSONObject group = scripts.getJSONObject(i);
            add(pending, group.optJSONArray("js"));
            add(pending, group.optJSONArray("css"));
        }

        var visited = new HashSet<String>();
        while (!pending.isEmpty()) {
            String path = pending.remove();
            if (!visited.add(path)) continue;
            String asset = read(assets, path);
            Pattern references = path.endsWith(".html") ? SCRIPT_TAG : path.endsWith(".mjs") ? MODULE_IMPORT : null;
            if (references != null) {
                var names = references.matcher(asset);
                while (names.find()) pending.add(relativeTo(path, names.group(1)));
            }
        }
        for (String required : new String[]{"guard.mjs", "page-map.js", "privacy.js"}) {
            if (!visited.contains(ROOT + required)) throw new AssertionError("Gecko Watch does not load " + required);
        }
    }

    private static void add(ArrayDeque<String> pending, JSONArray names) throws JSONException {
        if (names == null) return;
        for (int i = 0; i < names.length(); i++) pending.add(relativeTo(ROOT, names.getString(i)));
    }

    private static String relativeTo(String parent, String reference) {
        URI uri = URI.create(parent).resolve(reference).normalize();
        String path = uri.getPath();
        if (uri.isAbsolute() || uri.getRawAuthority() != null || path == null || !path.startsWith(ROOT)) {
            throw new AssertionError("Gecko Watch references an asset outside its package: " + reference);
        }
        return path;
    }

    private static String read(AssetManager assets, String path) throws IOException {
        try (var input = new InputStreamReader(assets.open(path.substring(1)), StandardCharsets.UTF_8)) {
            var source = new StringBuilder();
            char[] buffer = new char[4096];
            for (int read; (read = input.read(buffer)) != -1;) source.append(buffer, 0, read);
            if (source.length() == 0) throw new AssertionError("Empty Gecko Watch asset: " + path);
            return source.toString();
        }
    }
}
