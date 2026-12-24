package io.github.mymayankyadav.lemma.lifedata;

import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess.WorkflowReads;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/** Session memory only. A rule alias is not a local collection identifier. The ledger remains authoritative. */
final class SiteGrantBindings {
    private record Link(DeviceMeasures.Identity user, DeviceMeasures.Scope scope, String site,
                        long generation, long expires, WorkflowReads reads) {
        @Override public String toString() { return "Local site grant"; }
    }
    private final Map<String, Link> links = new HashMap<>();
    /** Links from before the last session change. They can only erase, once, for the same account. */
    private final Map<String, Link> retired = new HashMap<>();
    private String session;

    boolean put(LocalMeasureRequest request, DeviceMeasures.Scope scope, String selected, String token,
                long generation, long now) {
        return put(request, scope, selected, token, generation, now, null);
    }

    boolean put(LocalMeasureRequest request, DeviceMeasures.Scope scope, String selected, String token,
                long generation, long now, WorkflowReads reads) {
        if (!request.current(reads)) return false;
        links.values().removeIf(link -> link.expires() <= now);
        retired.values().removeIf(link -> link.expires() <= now);
        if (!request.site() || !"approve".equals(request.action()) || token == null ||
                request.expiresAt() <= now || !selected.matches("site_[1-9][0-9]{0,15}") ||
                links.size() >= 128 || links.containsKey(token)) return false;
        links.put(token, new Link(request.identity(), scope, selected, generation, request.expiresAt(), reads));
        return true;
    }

    JSONObject resolve(LocalMeasureRequest request, DeviceMeasures.Scope scope, long generation, long now) {
        boolean removing = "remove".equals(request.action());
        Link link = links.get(request.grant());
        if (link == null && removing) return erase(request, scope, now);
        if (link == null || !request.identity().equals(link.user()) || !scope.equals(link.scope())) return null;
        if (!removing && (!"read".equals(request.action()) || link.generation() != generation ||
                !request.current(link.reads()) || link.expires() <= now)) return null;
        if (removing || request.sharing()) links.remove(request.grant());
        return local(request, link);
    }

    /** The same session after a renewed token, or the replacement session of the same account.
     * The session that was replaced cannot use it. */
    private JSONObject erase(LocalMeasureRequest request, DeviceMeasures.Scope scope, long now) {
        Link link = retired.get(request.grant());
        DeviceMeasures.Identity user = request.identity();
        if (link == null || !user.owner().equals(link.user().owner()) || !scope.equals(link.scope()) ||
                (session == null ? user.sessionId().equals(link.user().sessionId())
                    : !user.sessionId().equals(session)) ||
                link.expires() <= now) return null;
        retired.remove(request.grant());
        return local(request, link);
    }

    private static JSONObject local(LocalMeasureRequest request, Link link) {
        try { return new JSONObject(request.scope().toString()).put("alias", link.site()); }
        catch (Exception malformed) { return null; }
    }

    /** A session change ends every read. Removal stays available to the account that approved it. */
    void clear() {
        links.forEach((token, link) -> { if (retired.size() < 128) retired.putIfAbsent(token, link); });
        links.clear();
        session = null;
    }

    /** Follows clear() with the session that is stored now. A sign-out or another account keeps nothing. */
    void follow(LifeDataSessionClient.SiteIdentity user) {
        retired.values().removeIf(link -> user == null || !link.user().owner().equals(user.owner()));
        session = user == null ? null : user.sessionId();
    }
}
