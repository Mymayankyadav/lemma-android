package io.github.mymayankyadav.lemma.gateway.keys;

import android.hardware.biometrics.BiometricManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

public final class ApprovalTest {
    private static final UUID ACCOUNT = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID DEVICE = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final UUID APPROVAL = UUID.fromString("00000000-0000-4000-8000-000000000003");
    private static final long ISSUED_AT = 1_700_000_000;

    public static void main(String[] args) throws Exception {
        for (String line : Files.readAllLines(Path.of(args[0]))) checkVector(line.split("\\t"));
        checkCancellation();
        checkBiometricAvailability();
        checkRegistration();
        System.out.println("A18 host checks passed for canonical frames, tampering, cancellation and registration");
    }

    private static void checkBiometricAvailability() throws Exception {
        int unavailable = BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE;
        var probes = new AtomicInteger();
        check(AndroidApprovalKeys.needsGuard(unavailable, true, 33, probes::incrementAndGet),
            "temporary sensor outage bypassed the guard");
        check(probes.get() == 0, "modern Keystore needs no extra probe");
        for (int sdk : new int[]{30, 31, 32}) {
            check(AndroidApprovalKeys.needsGuard(unavailable, true, sdk, probes::incrementAndGet),
                "legacy sensor outage rejected a measured enrollment");
            expectInvalid(() -> AndroidApprovalKeys.needsGuard(unavailable, true, sdk, () -> {
                throw new InvalidKeyException("No biometric SID");
            }));
        }
        check(probes.get() == 3, "legacy device did not check current enrollment");
        expectInvalid(() -> AndroidApprovalKeys.needsGuard(unavailable, false, 33, probes::incrementAndGet));
        check(!AndroidApprovalKeys.needsGuard(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED, true, 36,
                probes::incrementAndGet),
            "biometric removal confused with sensor outage");
    }

    private static void checkVector(String[] fields) throws Exception {
        byte[] bytes = HexFormat.of().parseHex(fields[1]);
        byte[] spki = Base64.getDecoder().decode(fields[2]);
        byte[] signature = Base64.getDecoder().decode(fields[4]);
        var key = LocalKeyRegistration.decodePublicKey(spki);
        check(fields[3].equals(LocalKeyRegistration.keyId(spki)), "wrong approval key ID");
        ApprovalFrame frame = ApprovalFrame.parse(bytes);
        check(Arrays.equals(frame.signingBytes(), bytes), "frame bytes changed");
        check(ACCOUNT.equals(frame.accountId()) && DEVICE.equals(frame.deviceId()), "registration context");
        check(!frame.isCurrent(ISSUED_AT - 1) && frame.isCurrent(ISSUED_AT) && frame.isCurrent(ISSUED_AT + 59)
            && !frame.isCurrent(ISSUED_AT + 60), "exclusive expiry");
        check(LocalKeyRegistration.verifySignature(key, frame.signingBytes(), signature), "valid signature refused");
        String json = new String(bytes, StandardCharsets.UTF_8);
        byte[] changed = utf8(json.replace("\"target\":\"", "\"target\":\"different-"));
        check(!LocalKeyRegistration.verifySignature(key, ApprovalFrame.parse(changed).signingBytes(), signature),
            "changed target verified");
        var copy = frame.signingBytes();
        copy[0] = 0;
        check(Arrays.equals(bytes, frame.signingBytes()), "returned bytes were mutable");
        bytes[0] = 0;
        check(frame.signingBytes()[0] == '{', "caller mutated frame");

        if (!fields[0].equals("order")) return;
        check(frame.promptTitle().equals("Approve: place order on amazon.in"), "order prompt title");
        var longHost = ApprovalFrame.parse(utf8(json.replace("amazon.in", "a".repeat(60) + ".example")));
        check(longHost.promptTitle().equals("Approve: place order") && longHost.promptSite().endsWith(".example"),
            "long site subtitle");
        check(!LocalKeyRegistration.verifySignature(key,
            ApprovalFrame.parse(utf8(json.replace("242.50", "242.51"))).signingBytes(), signature), "changed total verified");
        assertRejected(json + "\n");
        assertRejected(json.replace("\"amount\":\"242.50\"", "\"amount\":\"242.50\",\"amount\":\"242.50\""));
        assertRejected(json.replace("242.50", "\\ud800"));
        assertRejected(json.replace("1700000060", "1700000061"));
        assertRejected(json.replace("1700000000", "1.7e9"));
        assertRejected(json.replace("\"quantity\":2", "\"quantity\":9007199254740992"));
        assertRejected(json.replace("https://amazon.in", "https://amazon.in:443"));
        assertRejected(json.replace("https://amazon.in", "https://amazon.in@other.example"));
        assertRejected(json.replace("\"order\"", "\"pay\""));
        assertRejected(json.replace("\"242.50\"", "[".repeat(17) + "0" + "]".repeat(17)));
    }

    private static void checkCancellation() {
        var queue = new ArrayDeque<Runnable>();
        var results = new ArrayList<ApprovalSigner.Result>();
        var request = new ApprovalSigningRequest(queue::add, results::add);
        check(request.isPending(), "new signing request is terminal");
        request.cancel();
        request.finish(new ApprovalSigner.Signed("late", "late"));
        request.finish(ApprovalSigner.Refusal.REENROLLMENT_REQUIRED);
        request.cancel();
        check(!request.isPending() && queue.size() == 1 && results.isEmpty(), "cancellation queued more than once");
        queue.remove().run();
        check(results.equals(List.of(ApprovalSigner.Refusal.DECLINED)), "cancellation did not return declined");

        results.clear();
        var proof = new ApprovalSigner.Signed("key", "signature");
        var queuedProof = new ApprovalSigningRequest(queue::add, results::add);
        queuedProof.finish(proof);
        queuedProof.cancel();
        check(queue.size() == 1, "cancelling a queued proof posted a second callback");
        queue.remove().run();
        check(results.equals(List.of(ApprovalSigner.Refusal.DECLINED)), "queued proof was delivered after cancellation");

        results.clear();
        var deliveredProof = new ApprovalSigningRequest(queue::add, results::add);
        deliveredProof.finish(proof);
        queue.remove().run();
        deliveredProof.cancel();
        check(queue.isEmpty() && results.equals(List.of(proof)), "completed proof was delivered more than once");
    }

    private static void checkRegistration() throws Exception {
        var pairs = KeyPairGenerator.getInstance("EC");
        pairs.initialize(new ECGenParameterSpec("secp256r1"));
        var device = pairs.generateKeyPair().getPublic().getEncoded();
        var approval = pairs.generateKeyPair().getPublic().getEncoded();
        var keys = new DeviceKeyGateway.KeyOperations() {
            @Override public byte[] ensurePublicKey() { return device; }
            @Override public byte[] sign(byte[] payload) { throw new AssertionError("Registration tried to sign"); }
        };
        String rootKey = AppDevicePublicKey.encode(device);
        String approvalKey = AppDevicePublicKey.encode(approval);
        var registrationClient = new DeviceKeyGateway.RegistrationClient() {
            @Override public UUID register(UUID account, String token, String key, String label) {
                check(account.equals(ACCOUNT) && token.equals("fixture-token"), "device registration session");
                check(key.equals(rootKey) && label.equals("Fixture phone"), "A5 registration changed");
                return DEVICE;
            }

            @Override public UUID registerApproval(UUID account, String token, UUID deviceId, String deviceKey,
                    String key) {
                check(account.equals(ACCOUNT) && token.equals("fixture-token"), "approval registration session");
                check(deviceId.equals(DEVICE) && deviceKey.equals(rootKey), "approval parent device");
                check(key.equals(approvalKey), "approval public key encoding");
                return APPROVAL;
            }
        };
        var gateway = new DeviceKeyGateway(true, keys, registrationClient);
        var otherGateway = new DeviceKeyGateway(true, keys, registrationClient);
        var registration = gateway.register(ACCOUNT, "fixture-token", "Fixture phone");
        check(gateway.registerApprovalKey(registration, "fixture-token", approval).equals(APPROVAL), "receipt");
        check(gateway.registerApprovalKey(registration, "fixture-token", approval).equals(APPROVAL), "retry");
        expectInvalid(() -> otherGateway.registerApprovalKey(registration, "fixture-token", approval));
        expectInvalid(() -> gateway.registerApprovalKey(registration, "fixture-token", device));

        var unsupported = new DeviceKeyGateway(true, keys, registrationClient::register);
        var existing = unsupported.register(ACCOUNT, "fixture-token", "Fixture phone");
        try {
            unsupported.registerApprovalKey(existing, "fixture-token", approval);
            throw new AssertionError("Enrollment succeeded against a device-only server");
        } catch (IOException expected) {
            check(expected.getMessage().equals("Approval key registration is unavailable"), "unknown failure");
        }
    }

    private static void expectInvalid(Checked check) throws Exception {
        try {
            check.run();
            throw new AssertionError("Invalid registration was accepted");
        } catch (InvalidKeyException expected) {
            // The registration cannot be used to enroll a companion.
        }
    }

    @FunctionalInterface
    private interface Checked { void run() throws GeneralSecurityException, IOException; }

    private static void assertRejected(String json) {
        try {
            ApprovalFrame.parse(utf8(json));
            throw new AssertionError("Invalid frame accepted: " + json);
        } catch (IllegalArgumentException expected) {
            // Parsing rejects before Android can open a prompt.
        }
    }

    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
