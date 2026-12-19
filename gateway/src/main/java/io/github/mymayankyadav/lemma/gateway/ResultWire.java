package io.github.mymayankyadav.lemma.gateway;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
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
        if (outcome.imageBase64() != null) {
            if (command.protocol() != 3 || command.kind() != CommandGateway.Kind.SCREENSHOT
                    || !"done".equals(outcome.status())) throw new IllegalArgumentException("Unexpected image");
            put(result, "image_base64", outcome.imageBase64());
        }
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

    /** Core's view ACT receipt carries only ordered statuses and the optional secure-field refusal. */
    static boolean viewReceipt(CommandGateway.Claimed claim, byte[] encoded) {
        try {
            var result = new JSONObject(new String(encoded, StandardCharsets.UTF_8));
            var payload = result.getJSONObject("payload");
            var rows = payload.getJSONArray("results");
            int requested = claim.args().getJSONArray("steps").length();
            String outcome = WireValues.text(result, "outcome");
            boolean done = "done".equals(outcome);
            if (payload.length() != 2 || !"steps".equals(payload.opt("kind")) || rows.length() < 1
                    || rows.length() > requested || (done && rows.length() != requested)
                    || !(done || "refused".equals(outcome) || "paused".equals(outcome) || "stale_ref".equals(outcome))) {
                return false;
            }
            for (int index = 0; index < rows.length(); index++) {
                var row = rows.getJSONObject(index);
                String status = WireValues.text(row, "outcome");
                if (WireValues.integer(row, "step_index") != index
                        || !(status.equals("applied") || status.equals("refused") || status.equals("paused") || status.equals("stale_ref"))
                        || (done && !status.equals("applied")) || (!done && index == rows.length() - 1 && !status.equals(outcome))) {
                    return false;
                }
                if (row.has("code")) {
                    if (row.length() != 3 || !status.equals("refused") || !"secure_field".equals(row.opt("code"))) return false;
                } else if (row.length() != 2) return false;
            }
            return true;
        } catch (JSONException | IllegalArgumentException malformed) {
            return false;
        }
    }

    /** A paused Drive can report only scoped step statuses and identifiers from the original claim. */
    static boolean stepReceipt(CommandGateway.Claimed claim, byte[] encoded) {
        try {
            var result = new JSONObject(new String(encoded, StandardCharsets.UTF_8));
            var payload = result.getJSONObject("payload");
            var rows = payload.getJSONArray("results");
            var steps = claim.args().getJSONArray("steps");
            if (claim.protocol() == 3) {
                if (claim.kind() != CommandGateway.Kind.ACT || result.length() != 5 ||
                        WireValues.integer(result, "protocol_version") != 3 ||
                        !claim.id().toString().equals(result.opt("command_id")) || !result.has("completed_at") ||
                        !"paused".equals(result.opt("outcome")) || payload.length() != 2 ||
                        !"steps".equals(payload.opt("kind")) || steps.length() < 1 || steps.length() > 5 ||
                        rows.length() < 1 || rows.length() > steps.length()) return false;
                for (int i = 0; i < rows.length(); i++) {
                    var row = rows.getJSONObject(i);
                    var changed = row.getJSONObject("changed");
                    if (WireValues.integer(row, "step_index") != i || !(row.opt("settled") instanceof Boolean) ||
                            changed.length() != 3 || !(changed.opt("url") instanceof Boolean) ||
                            !(changed.opt("title") instanceof Boolean) || !(changed.opt("content") instanceof Boolean) ||
                            "secure_fill".equals(steps.getJSONObject(i).opt("kind"))) return false;
                    if ("applied".equals(row.opt("outcome"))) {
                        // The guarded page read may fail after the final effect, too.
                        if (row.length() != 4) return false;
                    } else if (row.length() != 5 || i != rows.length() - 1 || !"paused".equals(row.opt("outcome")) ||
                            !("owner_required".equals(row.opt("code")) || "human_check".equals(row.opt("code")))) {
                        return false;
                    }
                }
                return true;
            }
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
                    if (!paymentRow(payload, row, index)) return false;
                } else if (!stepRow(row, steps.getJSONObject(index))) {
                    return false;
                }
            }
            return true;
        } catch (JSONException malformed) {
            return false;
        }
    }

    /** A parked upload can carry only the exact signed evidence for fills completed under this claim. */
    static boolean fillReceipt(CommandGateway.Claimed claim, byte[] encoded, CommandGateway.FillVerifier verifier) {
        try {
            var wire = new JSONObject(new String(encoded, StandardCharsets.UTF_8));
            var payload = wire.getJSONObject("payload");
            if (!"steps".equals(payload.opt("kind")) || payload.length() != (payload.has("payment") ? 4 : 3)) return false;
            var audit = payload.getJSONArray("audit");
            var rows = payload.getJSONArray("results");
            var steps = claim.args().getJSONArray("steps");
            String status = WireValues.text(wire, "outcome");
            if (rows.length() == 0 || steps.length() > 5 || rows.length() > steps.length()
                    || !Set.of("done", "paused", "refused", "handed_over").contains(status)
                    || "done".equals(status) && rows.length() != steps.length()
                    || "handed_over".equals(status) != payload.has("payment")) return false;
            int marker = 0;
            for (int i = 0; i < rows.length(); i++) {
                var row = rows.getJSONObject(i);
                var step = steps.getJSONObject(i);
                if (WireValues.integer(row, "step_index") != i) return false;
                String outcome = WireValues.text(row, "outcome");
                if ("filled".equals(outcome)) {
                    if (row.length() != 2 || !"secure_fill".equals(step.opt("kind"))
                            || !fillEvidence(claim, step, i, audit.getJSONObject(marker++), audit.getJSONObject(marker++),
                                    verifier)) return false;
                } else if ("your_turn_payment".equals(outcome) && payload.has("payment")) {
                    if (i != rows.length() - 1 || !"handed_over".equals(status) || !paymentRow(payload, row, i)) return false;
                } else if (("expired".equals(outcome) || "declined".equals(outcome)) && i == rows.length() - 1) {
                    if (!"refused".equals(status) || row.length() != 2 || !"secure_fill".equals(step.opt("kind"))) return false;
                } else if (("applied".equals(outcome) && "secure_fill".equals(step.opt("kind"))) || !stepRow(row, step)) {
                    return false;
                }
            }
            return marker > 0 && marker == audit.length() && (!payload.has("payment")
                    || "your_turn_payment".equals(rows.getJSONObject(rows.length() - 1).opt("outcome")));
        } catch (JSONException | RuntimeException malformed) {
            return false;
        }
    }

    private static boolean fillEvidence(CommandGateway.Claimed claim, JSONObject step, int index,
            JSONObject approval, JSONObject filled, CommandGateway.FillVerifier verifier) throws JSONException {
        String kind = WireValues.text(step, "fill_kind");
        String origin = WireValues.text(approval, "origin");
        String performed = WireValues.text(approval, "performed_at");
        if (!Set.of("code", "password").contains(kind) || approval.length() != 5 || filled.length() != 4
                || !exactOrigin(origin) || !origin.equals(filled.opt("origin")) || !performed.equals(filled.opt("performed_at"))
                || WireValues.integer(approval, "step_index") != index || WireValues.integer(filled, "step_index") != index
                || !"approved_with_passkey".equals(approval.opt("event")) || !(kind + "_filled").equals(filled.opt("event"))) return false;
        var proof = approval.getJSONObject("approval");
        if (proof.length() != 4) return false;
        String raw = WireValues.text(proof, "frame_json");
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 4096) return false;
        var frame = new JSONObject(raw);
        long expires = WireValues.integer(frame, "expiresAtMillis");
        long at = Instant.parse(performed).toEpochMilli();
        if (frame.length() != 13 || WireValues.integer(frame, "version") != 1
                || !("secret.fill." + kind).equals(frame.opt("action")) || !kind.equals(frame.opt("kind"))
                || !origin.equals(frame.opt("origin")) || !claim.session().equals(WireValues.uuid(frame, "session"))
                || !WireValues.text(step, "target_ref").equals(frame.opt("field"))
                || expires < 60_000 || expires - 60_000 < claim.issued().toEpochMilli()
                || at < expires - 60_000 || at >= expires || at >= claim.expires().toEpochMilli()) return false;
        String signature = WireValues.text(proof, "signature_der_base64");
        if (signature.length() > 100) return false;
        return verifier.verifies(WireValues.uuid(proof, "enrollment_id"), WireValues.text(proof, "key_id"),
                bytes, Base64.getDecoder().decode(signature));
    }

    private static boolean paymentRow(JSONObject payload, JSONObject row, int index) throws JSONException {
        var handover = payload.getJSONObject("payment");
        return row.length() == 2 && "your_turn_payment".equals(row.opt("outcome")) && handover.length() == 2
                && WireValues.integer(handover, "step_index") == index && exactOrigin(WireValues.text(handover, "origin"));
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
