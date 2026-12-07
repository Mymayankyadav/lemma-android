package io.github.mymayankyadav.lemma.gateway;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.json.JSONObject;
import static io.github.mymayankyadav.lemma.gateway.WireValues.put;

final class ResultWire {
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
}
