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

    /** A paused Drive can report only scoped step statuses and identifiers from the original claim. */
    static boolean stepReceipt(CommandGateway.Claimed claim, byte[] encoded) {
        try {
            var result = new JSONObject(new String(encoded, StandardCharsets.UTF_8));
            var payload = result.getJSONObject("payload");
            var rows = payload.getJSONArray("results");
            var steps = claim.args().getJSONArray("steps");
            boolean payment = "handed_over".equals(result.opt("outcome")) && "steps".equals(payload.opt("kind"))
                    && payload.has("payment");
            if (payload.length() != (payment ? 3 : 2) || steps.length() < 1 || steps.length() > 5 || rows.length() > steps.length()) {
                return false;
            }
            boolean valid = switch (WireValues.text(result, "outcome")) {
                case "done" -> "steps".equals(payload.opt("kind")) && rows.length() == steps.length();
                case "paused", "handed_over" -> payment || policyError(payload.opt("reason"));
                default -> false;
            };
            if (!valid) return false;
            if (payment && rows.length() == 0) return false;
            for (int index = 0; index < rows.length(); index++) {
                var row = rows.getJSONObject(index);
                if (WireValues.integer(row, "step_index") != index) return false;
                if (payment && index == rows.length() - 1) {
                    var handover = payload.getJSONObject("payment");
                    if (row.length() != 2 || !"your_turn_payment".equals(row.opt("outcome")) || handover.length() != 2
                            || WireValues.integer(handover, "step_index") != index
                            || !exactOrigin(WireValues.text(handover, "origin"))) return false;
                } else if (!stepRow(row, steps.getJSONObject(index))) {
                    return false;
                }
            }
            return true;
        } catch (JSONException malformed) {
            return false;
        }
    }

    private static boolean exactOrigin(String value) {
        try {
            var uri = java.net.URI.create(value);
            String host = uri.getHost();
            int port = uri.getPort();
            return host != null && host.contains(".") && host.equals(host.toLowerCase(java.util.Locale.ROOT))
                    && port != 443 && port != 0 && port <= 65535
                    && value.equals("https://" + host + (port < 0 ? "" : ":" + port));
        } catch (IllegalArgumentException malformed) {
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
