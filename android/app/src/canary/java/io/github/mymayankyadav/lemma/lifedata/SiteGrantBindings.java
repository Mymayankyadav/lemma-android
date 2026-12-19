package io.github.mymayankyadav.lemma.lifedata;

import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/** Session memory only. A rule alias is not a local collection identifier. The ledger remains authoritative. */
final class SiteGrantBindings {
    private record Link(DeviceMeasures.Identity user, DeviceMeasures.Scope scope, String site,
                        long generation, long expires) {
        @Override public String toString() { return "Local site grant"; }
    }
    private final Map<String, Link> links = new HashMap<>();

    boolean put(LocalMeasureRequest request, DeviceMeasures.Scope scope, String selected, String token,
                long generation, long now) {
        links.values().removeIf(link -> link.expires() <= now);
        if (!request.site() || !"approve".equals(request.action()) || token == null ||
                request.expiresAt() <= now || !selected.matches("site_[1-9][0-9]{0,15}") ||
                links.size() >= 128 || links.containsKey(token)) return false;
        links.put(token, new Link(request.identity(), scope, selected, generation, request.expiresAt()));
        return true;
    }

    JSONObject resolve(LocalMeasureRequest request, DeviceMeasures.Scope scope, long generation, long now) {
        Link link = links.get(request.grant());
        if (link == null || !request.identity().equals(link.user()) || !scope.equals(link.scope())) return null;
        boolean removing = "remove".equals(request.action());
        if (!removing && (!"read".equals(request.action()) || link.generation() != generation ||
                link.expires() <= now)) return null;
        if (removing || request.sharing()) links.remove(request.grant());
        try { return new JSONObject(request.scope().toString()).put("alias", link.site()); }
        catch (Exception malformed) { return null; }
    }

    void clear() { links.clear(); }
}
