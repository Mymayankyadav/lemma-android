package io.github.mymayankyadav.lemma.bridge;

import java.util.UUID;
import org.json.JSONObject;

/** OS-L91 accepts exactly the existing task and run identifiers. No link can carry authority. */
public final class SearchRunAdapter {
    public interface Host {
        boolean available();
        boolean open(String owner, String task, String run);
    }

    private static volatile Host host;

    private SearchRunAdapter() {}

    public static void install(Host receiver) { host = receiver; }

    static boolean available() {
        Host receiver = host;
        return receiver != null && receiver.available();
    }

    static boolean valid(JSONObject request) {
        if (request == null || request.length() != 2
                || !(request.opt("task") instanceof String task) || !(request.opt("run") instanceof String run)
                || !task.matches("[A-Za-z0-9_-]{8,96}") || run.length() != 36) return false;
        try { return UUID.fromString(run).toString().equals(run); }
        catch (IllegalArgumentException malformed) { return false; }
    }

    static boolean open(String owner, JSONObject request) {
        Host receiver = host;
        return receiver != null && owner != null && !owner.isEmpty() && valid(request) && receiver.available()
            && receiver.open(owner, request.optString("task"), request.optString("run"));
    }
}
