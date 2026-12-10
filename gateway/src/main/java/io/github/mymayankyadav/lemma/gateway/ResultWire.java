package io.github.mymayankyadav.lemma.gateway;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;
import static io.github.mymayankyadav.lemma.gateway.WireValues.put;

final class ResultWire {
    private static final Set<String> POLICY_ERRORS = Set.of("denied", "unsupported", "stale_ref", "offline", "expired",
            "owner_required", "invalid_request");

    private ResultWire() {}

    static byte[] encode(CommandGateway.Queued command, CommandGateway.Outcome outcome, Instant now) {
        JSONObject result = new JSONObject();
        put(result, "protocol_version", command.protocol());
        put(result, "command_id", command.id().toString());
        // Core's wire format uses whole UTC seconds.
        put(result, "completed_at", now.truncatedTo(ChronoUnit.SECONDS).toString());
        if (command.protocol() == 2) {
            JSONObject payload = outcome.payload();
            if (command.kind() == CommandGateway.Kind.TAB && "refused".equals(outcome.status())) {
                // Tab and lookup refusals use different fields in the v2 contracts.
                payload = put(new JSONObject(), "reason", payload.opt("code"));
            }
            put(payload, "outcome", outcome.status());
            put(result, "result", payload);
        } else {
            put(result, "outcome", outcome.status());
            put(result, "payload", outcome.payload());
        }
        return result.toString().getBytes(StandardCharsets.UTF_8);
    }

    static Instant latestAuditSecond(CommandGateway.Outcome outcome) {
        var audit = outcome.payload().optJSONArray("audit");
        Instant latest = Instant.MIN;
        if (audit == null) return latest;
        for (int index = 0; index < audit.length(); index++) {
            var marker = audit.optJSONObject(index);
            if (marker == null || !marker.has("performed_at")) continue;
            var performed = Instant.parse(marker.optString("performed_at"));
            if (performed.isAfter(latest)) latest = performed;
        }
        return latest.truncatedTo(ChronoUnit.SECONDS);
    }

    /** A paused Drive can report only scoped step statuses and identifiers from the original claim. */
    static boolean stepReceipt(CommandGateway.Claimed claim, byte[] encoded) {
        try {
            var result = new JSONObject(new String(encoded, StandardCharsets.UTF_8));
            var payload = result.getJSONObject("payload");
            var rows = payload.getJSONArray("results");
            var steps = claim.args().getJSONArray("steps");
            if (payload.length() != 2 || steps.length() < 1 || steps.length() > 5 || rows.length() > steps.length()) {
                return false;
            }
            boolean valid = switch (WireValues.text(result, "outcome")) {
                case "done" -> "steps".equals(payload.opt("kind")) && rows.length() == steps.length();
                case "paused", "handed_over" -> policyError(payload.opt("reason"));
                default -> false;
            };
            if (!valid) return false;
            for (int index = 0; index < rows.length(); index++) {
                var row = rows.getJSONObject(index);
                if (WireValues.integer(row, "step_index") != index || !stepRow(row, steps.getJSONObject(index))) {
                    return false;
                }
            }
            return true;
        } catch (JSONException malformed) {
            return false;
        }
    }

    private static boolean stepRow(JSONObject row, JSONObject step) throws JSONException {
        return switch (WireValues.text(row, "outcome")) {
            case "applied" -> row.length() == 2;
            case "refused" -> row.length() == 3 && policyError(row.opt("code"));
            case "paused" -> row.length() == 3 && policyError(row.opt("reason"));
            case "stale_ref" -> row.length() == 3 && step.opt("target_ref") instanceof String reference
                    && WireValues.opaque(reference) && reference.equals(row.opt("target_ref"));
            default -> false;
        };
    }

    private static boolean policyError(Object value) {
        return value instanceof String code && POLICY_ERRORS.contains(code);
    }
}
