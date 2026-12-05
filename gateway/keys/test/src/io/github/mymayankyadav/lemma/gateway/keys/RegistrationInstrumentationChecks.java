package io.github.mymayankyadav.lemma.gateway.keys;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import javax.net.ssl.HttpsURLConnection;

final class RegistrationInstrumentationChecks {
    private static final URI ORIGIN = URI.create("https://fixture.example");
    private static final String API_KEY = "fixture-publishable-key";
    private static final String ACCESS_TOKEN = "fixture-access-token";
    private static final UUID ACCOUNT = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID OTHER_ACCOUNT = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final UUID DEVICE = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID SESSION = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID COMMAND = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID COMMAND_V2 = UUID.fromString("00000000-0000-4000-8000-000000000102");
    private static final UUID SESSION_V2 = UUID.fromString("00000000-0000-4000-8000-000000000101");
    private static final String LABEL = "Fixture phone";
    // Core 2ed68a65593d, v1/device-result.fixtures.json valid[1] and v2/device-tab-command.fixtures.json validResults[0].
    private static final String RESULT_V1 = "{\"protocol_version\":1,\"command_id\":\"" + COMMAND
        + "\",\"completed_at\":\"2026-12-03T10:00:00Z\",\"outcome\":\"refused\",\"payload\":{\"code\":\"denied\"}}";
    private static final String RESULT_V2 = "{\"command_id\":\"" + COMMAND_V2 + "\",\"completed_at\":\"2026-01-01T00:00:05Z\","
        + "\"protocol_version\":2,\"result\":{\"outcome\":\"done\",\"receipt\":{\"kind\":\"opened\",\"tab_ref\":\"fixture-new-tab\"}}}";

    private RegistrationInstrumentationChecks() {}

    static void checkApprovalTransport() throws Exception {
        UUID approval = UUID.fromString("00000000-0000-4000-8000-000000000018");
        String deviceKey = "p256v1:fixture-device";
        String approvalKey = "p256v1:fixture-approval";
        String receipt = "{\"id\":\"" + approval + "\",\"device_id\":\"" + DEVICE + "\",\"approval_key\":\""
            + approvalKey + "\"}";
        var connections = new ScriptedConnections(owner(ACCOUNT), new Response(200, receipt));
        var client = new SupabaseAppDevices(ORIGIN, API_KEY, connections);
        check(approval.equals(client.registerApproval(ACCOUNT, ACCESS_TOKEN, DEVICE, deviceKey, approvalKey)), "receipt ID");
        checkRequest(connections.requests.get(0), "GET", "/auth/v1/user");
        var request = connections.requests.get(1);
        checkRequest(request, "POST", "/rest/v1/rpc/register_app_device_approval");
        var rpc = new JSONObject(request.requestBody.toString(StandardCharsets.UTF_8.name()));
        check(rpc.length() == 3 && rpc.getString("p_device_id").equals(DEVICE.toString())
            && rpc.getString("p_device_key").equals(deviceKey) && rpc.getString("p_approval_key").equals(approvalKey),
            "approval key registration RPC fields");

        var wrongOwner = new ScriptedConnections(owner(OTHER_ACCOUNT));
        expect(IOException.class, () -> new SupabaseAppDevices(ORIGIN, API_KEY, wrongOwner)
            .registerApproval(ACCOUNT, ACCESS_TOKEN, DEVICE, deviceKey, approvalKey));
        check(wrongOwner.requests.size() == 1, "wrong owner reached the approval endpoint");
        var missing = new ScriptedConnections(owner(ACCOUNT), new Response(404, ""));
        expect(IOException.class, () -> new SupabaseAppDevices(ORIGIN, API_KEY, missing)
            .registerApproval(ACCOUNT, ACCESS_TOKEN, DEVICE, deviceKey, approvalKey));
        check(missing.requests.size() == 2, "missing approval endpoint fell back to an app_devices insert");
        var badReceipt = new ScriptedConnections(owner(ACCOUNT), new Response(200, receipt.replace(approvalKey, deviceKey)));
        expect(IOException.class, () -> new SupabaseAppDevices(ORIGIN, API_KEY, badReceipt)
            .registerApproval(ACCOUNT, ACCESS_TOKEN, DEVICE, deviceKey, approvalKey));
    }

    static SignedDeviceResult run(AndroidDeviceKeys keys) throws Exception {
        var receipt = new Response(200, "{\"id\":\"" + DEVICE + "\",\"label\":\"" + LABEL + "\",\"platform\":\"android\"}");
        var connections = new ScriptedConnections(owner(ACCOUNT), receipt, owner(ACCOUNT), receipt);
        var gateway = gateway(keys, true, connections);
        var registration = gateway.register(ACCOUNT, ACCESS_TOKEN, " " + LABEL + " ");
        var retry = gateway.register(ACCOUNT, ACCESS_TOKEN, LABEL);
        check(registration.accountId().equals(ACCOUNT) && registration.deviceId().equals(DEVICE), "registered identity");
        check(registration.deviceId().equals(retry.deviceId()) && registration.deviceKey().equals(retry.deviceKey()),
            "registration retry used the original identity");
        byte[] spki = keys.ensureDeviceKey().spki();
        check(Arrays.equals(spki, AppDevicePublicKey.decode(registration.deviceKey()).getEncoded()), "registered the full Keystore public key");
        check(connections.requests.size() == 4, "authenticated each registration before writing");
        for (int index = 0; index < connections.requests.size(); index += 2) {
            var authenticate = connections.requests.get(index);
            var register = connections.requests.get(index + 1);
            checkRequest(authenticate, "GET", "/auth/v1/user");
            checkRequest(register, "POST", "/rest/v1/rpc/register_app_device");
            check(authenticate.requestBody.size() == 0, "auth GET has no body");
            var rpc = new JSONObject(register.requestBody.toString(StandardCharsets.UTF_8.name()));
            check(rpc.length() == 3 && LABEL.equals(rpc.getString("p_label")) && "android".equals(rpc.getString("p_platform"))
                && registration.deviceKey().equals(rpc.getString("p_key")), "exact Core registration RPC fields");
        }

        var wrongAccount = new ScriptedConnections(owner(OTHER_ACCOUNT));
        expect(IOException.class, () -> gateway(keys, true, wrongAccount).register(ACCOUNT, ACCESS_TOKEN, LABEL));
        check(wrongAccount.requests.size() == 1, "cross-account token reached only the authentication check");
        var redirected = new ScriptedConnections(new Response(302, ""));
        expect(IOException.class, () -> gateway(keys, true, redirected).register(ACCOUNT, ACCESS_TOKEN, LABEL));
        check(redirected.requests.size() == 1 && !redirected.requests.get(0).getInstanceFollowRedirects(), "refuses redirects");
        var invalidReceipt = new ScriptedConnections(owner(ACCOUNT), new Response(200, "{\"id\":\"bad\"}"));
        expect(IOException.class, () -> gateway(keys, true, invalidReceipt).register(ACCOUNT, ACCESS_TOKEN, LABEL));
        var disabled = new ScriptedConnections();
        expect(IllegalStateException.class, () -> gateway(keys, false, disabled).register(ACCOUNT, ACCESS_TOKEN, LABEL));
        check(disabled.requests.isEmpty(), "disabled registration made no HTTP calls");

        var context = new SignedDeviceResult.Context(ACCOUNT, DEVICE, COMMAND, SESSION);
        var result = gateway.signResult(registration, context, utf8(RESULT_V1));
        check(result.verify(context, registration.deviceKey()), "verified a signed Core v1 result");
        check(Arrays.equals(result.resultUtf8(), utf8(RESULT_V1)), "retained exact v1 result bytes");
        var contextV2 = new SignedDeviceResult.Context(ACCOUNT, DEVICE, COMMAND_V2, SESSION_V2);
        check(gateway.signResult(registration, contextV2, utf8(RESULT_V2)).verify(contextV2, registration.deviceKey()),
            "verified a signed Core v2 result in its browser session");
        var noSessionV2 = new SignedDeviceResult.Context(ACCOUNT, DEVICE, COMMAND_V2, null);
        byte[] resultV2 = utf8(RESULT_V2);
        expect(IllegalArgumentException.class, () -> gateway.signResult(registration, noSessionV2, resultV2));
        byte[] unscopedV2Signature = keys.signDeviceResult(SignedDeviceResult.signingPayload(noSessionV2, resultV2));
        check(!new SignedDeviceResult(noSessionV2, resultV2, unscopedV2Signature).verify(noSessionV2, registration.deviceKey()),
            "a Core v2 result cannot verify without the required session, even with a valid signature");

        var otherAccount = new SignedDeviceResult.Context(OTHER_ACCOUNT, DEVICE, COMMAND, SESSION);
        var otherDevice = new SignedDeviceResult.Context(ACCOUNT, COMMAND, COMMAND, SESSION);
        var otherSession = new SignedDeviceResult.Context(ACCOUNT, DEVICE, COMMAND, null);
        expect(InvalidKeyException.class, () -> gateway.signResult(registration, otherAccount, utf8(RESULT_V1)));
        expect(InvalidKeyException.class, () -> gateway.signResult(registration, otherDevice, utf8(RESULT_V1)));
        expect(IllegalArgumentException.class, () -> gateway.signResult(registration, contextV2, utf8(RESULT_V1)));
        check(!new SignedDeviceResult(otherSession, result.resultUtf8(), result.signatureDer()).verify(otherSession, registration.deviceKey()),
            "a proof cannot be reused without its original browser session");
        check(!new SignedDeviceResult(context, utf8(RESULT_V1 + " "), result.signatureDer()).verify(context, registration.deviceKey()),
            "a proof cannot be reused with different result bytes");
        expect(IllegalArgumentException.class, () -> gateway.signResult(registration, context, utf8(RESULT_V1.replace(
            "\"command_id\":", "\"command_id\":\"" + COMMAND_V2 + "\",\"command_id\":"))));
        expect(IllegalArgumentException.class, () -> gateway.signResult(registration, context, utf8(RESULT_V1 + "{}")));
        expect(IllegalArgumentException.class, () -> gateway.signResult(registration, context, utf8(RESULT_V1.replace(
            "\"protocol_version\":1", "\"protocol_version\":2"))));
        expect(IllegalArgumentException.class, () -> gateway.signResult(registration, context, new byte[1024 * 1024 + 1]));
        var invalidUtf8 = utf8(RESULT_V1);
        invalidUtf8[invalidUtf8.length - 1] = (byte) 0xff;
        expect(IllegalArgumentException.class, () -> gateway.signResult(registration, context, invalidUtf8));
        return result;
    }

    private static DeviceKeyGateway gateway(AndroidDeviceKeys keys, boolean enabled, ScriptedConnections connections) {
        return new DeviceKeyGateway(enabled, keys, new SupabaseAppDevices(ORIGIN, API_KEY, connections));
    }

    private static Response owner(UUID account) {
        return new Response(200, "{\"id\":\"" + account + "\"}");
    }

    private static void checkRequest(FixtureConnection connection, String method, String path) {
        check(ORIGIN.resolve(path).toString().equals(connection.getURL().toString()) && method.equals(connection.getRequestMethod()),
            "correct HTTP method and endpoint");
        check(API_KEY.equals(connection.getRequestProperty("apikey"))
            && ("Bearer " + ACCESS_TOKEN).equals(connection.getRequestProperty("Authorization")), "authenticated request headers");
        check(!connection.getInstanceFollowRedirects() && !connection.getUseCaches() && connection.disconnected,
            "request disabled redirects and caching and closed its connection");
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }

    @FunctionalInterface
    private interface Attempt { void run() throws Exception; }

    private static void expect(Class<? extends Exception> type, Attempt attempt) throws Exception {
        try {
            attempt.run();
        } catch (Exception error) {
            if (type.isInstance(error)) return;
            throw error;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private record Response(int status, String body) {}

    private static final class ScriptedConnections implements SupabaseAppDevices.Connections {
        private final List<Response> responses;
        final List<FixtureConnection> requests = new ArrayList<>();

        ScriptedConnections(Response... responses) {
            this.responses = List.of(responses);
        }

        @Override
        public HttpsURLConnection open(URL endpoint) {
            check(requests.size() < responses.size(), "unexpected outbound request");
            var connection = new FixtureConnection(endpoint, responses.get(requests.size()));
            requests.add(connection);
            return connection;
        }
    }

    private static final class FixtureConnection extends HttpsURLConnection {
        private final Response response;
        final ByteArrayOutputStream requestBody = new ByteArrayOutputStream();
        boolean disconnected;

        FixtureConnection(URL endpoint, Response response) {
            super(endpoint);
            this.response = response;
        }

        @Override public void connect() { throw new AssertionError("Fixture must stay offline"); }
        @Override public void disconnect() { disconnected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public int getResponseCode() { return response.status(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(utf8(response.body())); }
        @Override public OutputStream getOutputStream() { return requestBody; }
        @Override public String getCipherSuite() { throw new AssertionError("Fixture must stay offline"); }
        @Override public Certificate[] getLocalCertificates() { throw new AssertionError("Fixture must stay offline"); }
        @Override public Certificate[] getServerCertificates() { throw new AssertionError("Fixture must stay offline"); }
    }
}
