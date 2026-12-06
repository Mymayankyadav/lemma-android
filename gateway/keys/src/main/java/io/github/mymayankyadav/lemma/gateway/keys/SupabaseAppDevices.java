package io.github.mymayankyadav.lemma.gateway.keys;

import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/** Uses the same authenticated registration RPC as the Core app. */
final class SupabaseAppDevices implements DeviceKeyGateway.RegistrationClient {
    private static final int TIMEOUT_MS = 8_000;
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final String APPROVAL_RPC = "/rest/v1/rpc/register_app_device_approval";
    private static final String JSON_UNQUOTED_CHARACTERS = "{}[],: \t\r\n0123456789-+.eEnulltruefalse";
    private static final Pattern JSON_UNICODE_ESCAPE = Pattern.compile("[0-9a-fA-F]{4}");
    private final URI projectOrigin;
    private final String publishableKey;
    private final Connections connections;

    @FunctionalInterface
    interface Connections {
        HttpsURLConnection open(URL endpoint) throws IOException;
    }

    @FunctionalInterface
    private interface ResponseReader<T> {
        T read(byte[] bytes) throws IOException, JSONException;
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
            var receipt = request("POST", "/rest/v1/rpc/register_app_device", token, body, SupabaseAppDevices::readObject);
            if (!"android".equals(receipt.opt("platform")) || !label.equals(receipt.opt("label"))) {
                throw new IOException("Invalid app_devices registration receipt");
            }
            return responseId(receipt, "id");
        } catch (JSONException e) {
            throw new IOException("Could not encode app_devices registration", e);
        }
    }

    @Override
    public UUID registerApproval(UUID accountId, String accessToken, UUID deviceId, String deviceKey,
            String approvalKey, long revision) throws IOException {
        return postApproval(authenticate(accountId, accessToken), deviceId, deviceKey, approvalKey, revision);
    }

    @Override
    public UUID registerApproval(UUID accountId, String accessToken, UUID deviceId, String deviceKey,
            String approvalKey, long revision, DeviceKeyGateway.ApprovalKeyCheck current)
            throws GeneralSecurityException, IOException {
        String token = authenticate(accountId, accessToken);
        current.requireCurrent();
        return postApproval(token, deviceId, deviceKey, approvalKey, revision);
    }

    private UUID postApproval(String token, UUID deviceId, String deviceKey, String approvalKey, long revision)
            throws IOException {
        if (revision <= 0) throw new IllegalArgumentException("Approval enrollment revision must be positive");
        try {
            byte[] body = new JSONObject().put("p_device_id", deviceId.toString()).put("p_device_key", deviceKey)
                .put("p_approval_key", approvalKey).put("p_revision", revision).toString().getBytes(StandardCharsets.UTF_8);
            var receipt = request("POST", APPROVAL_RPC, token, body, bytes -> readApprovalResponse(bytes, JSONObject.class));
            if (receipt.length() != 5 || !deviceId.toString().equals(receipt.opt("device_id"))
                    || !approvalKey.equals(receipt.opt("approval_key")) || approvalRevision(receipt) != revision
                    || !(receipt.opt("created_at") instanceof String createdAt)) {
                throw new IOException("Invalid approval key registration receipt");
            }
            OffsetDateTime.parse(createdAt);
            return responseId(receipt, "enrollment_id");
        } catch (DateTimeParseException e) {
            throw new IOException("Invalid approval key registration receipt", e);
        } catch (JSONException e) {
            throw new IOException("Could not encode approval key registration", e);
        }
    }

    @Override
    public DeviceKeyGateway.ActiveApproval activeApproval(UUID accountId, String accessToken, UUID deviceId)
            throws IOException {
        String token = authenticate(accountId, accessToken);
        String path = "/rest/v1/app_device_approval_keys?device_id=eq." + deviceId
            + "&retired_at=is.null&select=device_id,approval_key,revision&limit=2";
        var rows = request("GET", path, token, null, bytes -> readApprovalResponse(bytes, JSONArray.class));
        if (rows.length() == 0) return null;
        var row = rows.optJSONObject(0);
        if (rows.length() != 1 || row == null || row.length() != 3 || !deviceId.toString().equals(row.opt("device_id"))
                || !(row.opt("approval_key") instanceof String approvalKey)) {
            throw new IOException("Invalid active approval key response");
        }
        try {
            AppDevicePublicKey.decode(approvalKey);
        } catch (GeneralSecurityException e) {
            throw new IOException("Invalid active approval key response", e);
        }
        return new DeviceKeyGateway.ActiveApproval(approvalRevision(row), approvalKey);
    }

    private String authenticate(UUID accountId, String accessToken) throws IOException {
        String token = headerValue(accessToken);
        UUID authenticatedAccount = responseId(
            request("GET", "/auth/v1/user", token, null, SupabaseAppDevices::readObject), "id");
        if (!authenticatedAccount.equals(accountId)) throw new IOException("The Supabase session belongs to another account");
        return token;
    }

    private <T> T request(String method, String path, String accessToken, byte[] body, ResponseReader<T> reader)
            throws IOException {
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
            if (status != 200) {
                if (APPROVAL_RPC.equals(path) && status >= 400 && isStaleApproval(connection)) {
                    throw new DeviceKeyGateway.StaleApprovalEnrollmentException();
                }
                throw new IOException("Supabase request failed with HTTP " + status);
            }
            try (var input = connection.getInputStream()) {
                return reader.read(readBytes(input));
            }
        } catch (JSONException e) {
            throw new IOException("Invalid Supabase response", e);
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readBytes(InputStream input) throws IOException {
        var response = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (response.size() + read > MAX_RESPONSE_BYTES) throw new IOException("Supabase response exceeds limit");
            response.write(buffer, 0, read);
        }
        return response.toByteArray();
    }

    private static JSONObject readObject(byte[] bytes) throws IOException, JSONException {
        var tokens = new JSONTokener(new String(bytes, StandardCharsets.UTF_8));
        if (tokens.nextValue() instanceof JSONObject result && tokens.nextClean() == 0) return result;
        throw new IOException("Invalid Supabase response");
    }

    private static <T> T readApprovalResponse(byte[] bytes, Class<T> type) throws IOException, JSONException {
        String source = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        checkApprovalJsonSyntax(source);
        try (var json = new JsonReader(new StringReader(source))) {
            Object result;
            if (JSONObject.class.equals(type)) {
                result = readApprovalFields(json);
            } else {
                var rows = new JSONArray();
                json.beginArray();
                while (json.hasNext()) {
                    if (rows.length() == 1) throw new IOException("Multiple active approval key records");
                    rows.put(readApprovalFields(json));
                }
                json.endArray();
                result = rows;
            }
            if (json.peek() == JsonToken.END_DOCUMENT) return type.cast(result);
            throw new IOException("Invalid approval enrollment response");
        } catch (IllegalStateException | NumberFormatException e) {
            throw new IOException("Invalid approval enrollment response", e);
        }
    }

    private static JSONObject readApprovalFields(JsonReader json) throws IOException, JSONException {
        var fields = new JSONObject();
        json.beginObject();
        while (json.hasNext()) {
            String name = json.nextName();
            if (fields.has(name)) throw new IOException("Duplicate approval enrollment field");
            Object value = switch (json.peek()) {
                case STRING -> json.nextString();
                case NUMBER -> Long.parseLong(json.nextString());
                case NULL -> {
                    json.nextNull();
                    yield JSONObject.NULL;
                }
                default -> throw new IOException("Invalid approval enrollment field");
            };
            fields.put(name, value);
        }
        json.endObject();
        return fields;
    }

    private static void checkApprovalJsonSyntax(String source) throws IOException {
        // Android's JsonReader also accepts object semicolons, uppercase literals and arbitrary string escapes.
        boolean inString = false;
        for (int index = 0; index < source.length(); index++) {
            char value = source.charAt(index);
            if (value == '"') {
                inString = !inString;
            } else if (inString && value == '\\') {
                if (++index == source.length()) throw new IOException("Invalid approval enrollment JSON escape");
                char escape = source.charAt(index);
                if (escape == 'u') {
                    int end = index + 5;
                    if (end > source.length() || !JSON_UNICODE_ESCAPE.matcher(source).region(index + 1, end).matches()) {
                        throw new IOException("Invalid approval enrollment JSON escape");
                    }
                    index = end - 1;
                } else if ("\"\\/bfnrt".indexOf(escape) < 0) {
                    throw new IOException("Invalid approval enrollment JSON escape");
                }
            } else if (inString ? value < 0x20 : JSON_UNQUOTED_CHARACTERS.indexOf(value) < 0) {
                throw new IOException("Invalid approval enrollment JSON character");
            }
        }
    }

    private static boolean isStaleApproval(HttpsURLConnection connection) {
        try (var input = connection.getErrorStream()) {
            return input != null && "stale approval enrollment".equals(
                readApprovalResponse(readBytes(input), JSONObject.class).opt("message"));
        } catch (IOException | JSONException e) {
            return false;
        }
    }

    private static long approvalRevision(JSONObject response) throws IOException {
        if (response.opt("revision") instanceof Long revision && revision > 0) return revision;
        throw new IOException("Invalid approval enrollment revision");
    }

    private static UUID responseId(JSONObject response, String field) throws IOException {
        Object value = response.opt(field);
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
