package io.github.mymayankyadav.lemma.gateway;

import java.util.Map;
import java.util.UUID;

/** Life pushes are wake-ups or notification references. They never contain executable arguments. */
public record LifePush(Kind kind, UUID owner, UUID request, long epoch) {
    public enum Kind { ACCESS_REQUEST, DRIVE_REQUEST, COMMAND_PENDING, STOP }

    public static boolean isLife(String kind) {
        return "access_request".equals(kind) || "drive_request".equals(kind)
                || "command_pending".equals(kind) || "stop".equals(kind);
    }

    public static LifePush parse(Map<String, String> data, UUID currentOwner) {
        if (data == null || currentOwner == null) return null;
        try {
            String kind = data.get("kind");
            String suppliedOwner = data.get("owner_id");
            if (suppliedOwner != null && !currentOwner.toString().equals(suppliedOwner)) return null;
            UUID owner = suppliedOwner == null ? null : currentOwner;
            if ("command_pending".equals(kind)) return new LifePush(Kind.COMMAND_PENDING, owner, null, -1);
            if ("stop".equals(kind)) {
                String epoch = data.get("epoch");
                if (epoch == null || !epoch.matches("[0-9]{1,19}")) return null;
                return new LifePush(Kind.STOP, owner, null, Long.parseLong(epoch));
            }
            if ("access_request".equals(kind) || "drive_request".equals(kind)) {
                String id = data.get("request_id");
                if (id == null) return null;
                UUID request = UUID.fromString(id);
                if (!request.toString().equals(id)) return null;
                return new LifePush("access_request".equals(kind) ? Kind.ACCESS_REQUEST : Kind.DRIVE_REQUEST,
                        owner, request, -1);
            }
            return null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** Platforms may omit the owner in a push sent on a formerly registered token. */
    public boolean canStopLocally() {
        return kind == Kind.STOP && owner != null;
    }
}
