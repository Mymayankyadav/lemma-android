package io.github.mymayankyadav.lemma.lifedata;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import org.json.JSONObject;

/** Enumerate the complete response shape using Android's public JSONObject API. */
final class JsonKeys {
    private JsonKeys() {}

    static Set<String> of(JSONObject object) {
        Set<String> names = new HashSet<>();
        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            names.add(keys.next());
        }
        return names;
    }
}
