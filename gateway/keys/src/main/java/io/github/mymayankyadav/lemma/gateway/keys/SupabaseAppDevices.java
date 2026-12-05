package io.github.mymayankyadav.lemma.gateway.keys;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

import javax.net.ssl.HttpsURLConnection;

/** Uses the same authenticated registration RPC as the Core app. */
final class SupabaseAppDevices implements DeviceKeyGateway.RegistrationClient {
    private static final int TIMEOUT_MS = 8_000;
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private final URI projectOrigin;
    private final String publishableKey;
    private final Connections connections;

    @FunctionalInterface
    interface Connections {
        HttpsURLConnection open(URL endpoint) throws IOException;
    }

    SupabaseAppDevices(URI projectOrigin, String publishableKey) {
        this(projectOrigin, publishableKey, endpoint -> (HttpsURLConnection) endpoint.openConnection());
    }

    SupabaseAppDevices(URI projectOrigin, String publishableKey, Connections connections) {
        Objects.requireNonNull(projectOrigin, "projectOrigin");
        if (!"https".equalsIgnoreCase(projectOrigin.getScheme()) || projectOrigin.getHost() == null
                || projectOrigin.getRawUserInfo() != null || projectOrigin.getRawQuery() != null
                || projectOrigin.getRawFragment() != null
                || !(projectOrigin.getRawPath().isEmpty() || projectOrigin.getRawPath().equals("/"))) {
            throw new IllegalArgumentException("A trusted HTTPS Supabase project origin is required");
        }
        this.projectOrigin = projectOrigin;
        this.publishableKey = headerValue(publishableKey);
        this.connections = Objects.requireNonNull(connections, "connections");
    }

    @Override
    public UUID register(UUID accountId, String accessToken, String deviceKey, String label) throws IOException {
        String token = authenticate(accountId, accessToken);
        try {
            byte[] body = new JSONObject().put("p_key", deviceKey).put("p_label", label)
                .put("p_platform", "android").toString().getBytes(StandardCharsets.UTF_8);
            var receipt = request("POST", "/rest/v1/rpc/register_app_device", token, body);
            if (!"android".equals(receipt.opt("platform")) || !label.equals(receipt.opt("label"))) {
                throw new IOException("Invalid app_devices registration receipt");
            }
            return responseId(receipt);
        } catch (JSONException e) {
            throw new IOException("Could not encode app_devices registration", e);
        }
    }

    @Override
    public UUID registerApproval(UUID accountId, String accessToken, UUID deviceId, String deviceKey, String approvalKey)
            throws IOException {
        String token = authenticate(accountId, accessToken);
        try {
            byte[] body = new JSONObject().put("p_device_id", deviceId.toString()).put("p_device_key", deviceKey)
                .put("p_approval_key", approvalKey).toString().getBytes(StandardCharsets.UTF_8);
            var receipt = request("POST", "/rest/v1/rpc/register_app_device_approval", token, body);
            if (!deviceId.toString().equals(receipt.opt("device_id")) || !approvalKey.equals(receipt.opt("approval_key"))) {
                throw new IOException("Invalid approval key registration receipt");
            }
            return responseId(receipt);
        } catch (JSONException e) {
            throw new IOException("Could not encode approval key registration", e);
        }
    }

    private String authenticate(UUID accountId, String accessToken) throws IOException {
        String token = headerValue(accessToken);
        UUID authenticatedAccount = responseId(request("GET", "/auth/v1/user", token, null));
        if (!authenticatedAccount.equals(accountId)) throw new IOException("The Supabase session belongs to another account");
        return token;
    }

    private JSONObject request(String method, String path, String accessToken, byte[] body) throws IOException {
        var connection = connections.open(projectOrigin.resolve(path).toURL());
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestMethod(method);
            connection.setRequestProperty("apikey", publishableKey);
            connection.setRequestProperty("Authorization", "Bearer " + accessToken);
            connection.setRequestProperty("Accept", "application/json");
            if (body != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                try (var output = connection.getOutputStream()) {
                    output.write(body);
                }
            }
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("Supabase request failed with HTTP " + status);
            try (var input = connection.getInputStream()) {
                var response = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (response.size() + read > MAX_RESPONSE_BYTES) throw new IOException("Supabase response exceeds limit");
                    response.write(buffer, 0, read);
                }
                var tokens = new JSONTokener(response.toString(StandardCharsets.UTF_8.name()));
                if (tokens.nextValue() instanceof JSONObject result && tokens.nextClean() == 0) return result;
                throw new IOException("Invalid Supabase response");
            }
        } catch (JSONException e) {
            throw new IOException("Invalid Supabase response", e);
        } finally {
            connection.disconnect();
        }
    }

    private static UUID responseId(JSONObject response) throws IOException {
        Object value = response.opt("id");
        if (value instanceof String id && id.length() == 36) {
            try {
                var uuid = UUID.fromString(id);
                if (uuid.toString().equals(id)) return uuid;
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid Supabase response ID", e);
            }
        }
        throw new IOException("Invalid Supabase response ID");
    }

    private static String headerValue(String value) {
        if (value == null || !value.matches("[!-~]+")) throw new IllegalArgumentException("Invalid Supabase credential");
        return value;
    }
}
