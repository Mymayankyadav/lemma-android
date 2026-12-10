package io.github.mymayankyadav.lemma.gateway.keys;

import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.security.keystore.UserNotAuthenticatedException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyPairGenerator;
import java.security.SignatureException;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class ApprovalTest {
    private static final UUID ACCOUNT = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID DEVICE = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final String TOKEN = "fixture-token";
    private static final long ISSUED_AT = 1_796_490_000_123L;

    public static void main(String[] args) throws Exception {
        var vectors = Path.of(args[0]);
        for (String line : Files.readAllLines(vectors)) checkVector(line.split("\\t"));
        checkCancellation();
        checkFreshAuthenticationRefusal();
        checkBiometricAvailability();
        checkRegistration(Files.createDirectory(vectors.resolveSibling("enrollment")));
        RegistrationInstrumentationChecks.checkApprovalTransport();
        System.out.println("A18 host checks passed for canonical frames, tampering, cancellation and OS-L40 registration");
    }

    private static void checkFreshAuthenticationRefusal() throws Exception {
        var unrelated = new SignatureException("User authentication required", new IOException("provider offline"));
        try {
            ApprovalInstrumentation.requireFreshAuthentication(() -> { throw unrelated; });
            throw new AssertionError("unrelated provider failure counted as fresh-authentication refusal");
        } catch (SignatureException failure) {
            check(failure == unrelated, "lost the original signing failure");
        }
        var auth = new UserNotAuthenticatedException();
        ApprovalInstrumentation.requireFreshAuthentication(() -> { throw auth; });
        ApprovalInstrumentation.requireFreshAuthentication(() -> { throw new SignatureException(auth); });
    }

    private static void checkBiometricAvailability() throws Exception {
        int unavailable = BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE;
        int noneEnrolled = BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED;
        AndroidApprovalKeys.EnrollmentProbe unexpectedProbe = () -> {
            throw new AssertionError("Enrollment can be checked without a temporary key");
        };
        check(AndroidApprovalKeys.needsGuard(noneEnrolled, true, 33, unexpectedProbe),
            "an unused sensor's prompt status discarded the enrolled sensor's guard");
        check(AndroidApprovalKeys.needsGuard(unavailable, true, 36, unexpectedProbe),
            "temporary sensor outage bypassed the guard");
        for (int sdk : new int[]{30, 31, 32}) {
            check(AndroidApprovalKeys.needsGuard(noneEnrolled, true, sdk, () -> true),
                "legacy prompt status discarded the enrolled sensor's guard");
            check(!AndroidApprovalKeys.needsGuard(noneEnrolled, true, sdk, () -> false),
                "legacy guard accepted a confirmed empty enrollment");
            check(AndroidApprovalKeys.needsGuard(unavailable, true, sdk, () -> true),
                "legacy sensor outage rejected a measured enrollment");
            check(!AndroidApprovalKeys.needsGuard(unavailable, true, sdk, () -> false),
                "legacy sensor outage with confirmed removal must retire the guarded key on API " + sdk);
            expectInvalid(() -> AndroidApprovalKeys.needsGuard(unavailable, false, sdk, () -> false));
            expectInvalid(() -> AndroidApprovalKeys.needsGuard(unavailable, true, sdk, () -> {
                throw new InvalidKeyException("Biometric enrollment probe failed");
            }));
        }
        for (int status : new int[]{BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT,
                BiometricManager.BIOMETRIC_ERROR_NOT_ENABLED_FOR_APPS}) {
            check(AndroidApprovalKeys.needsGuard(status, true, 36, unexpectedProbe),
                "an enrolled but unusable sensor blocked device credential fallback");
            check(AndroidApprovalKeys.needsGuard(status, false, 36, unexpectedProbe),
                "an enrolled but unusable sensor bypassed the first enrollment guard");
        }
        check(AndroidApprovalKeys.needsGuard(noneEnrolled, false, 36, () -> true),
            "credential-only key missed an unavailable first biometric");
        check(!AndroidApprovalKeys.needsGuard(noneEnrolled, false, 36, () -> false),
            "credential-only phone with no enrollment needs no guard");
        check(!AndroidApprovalKeys.needsGuard(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE, false, 30, () -> false),
            "phone without biometric hardware needs no guard");
        check(!AndroidApprovalKeys.needsGuard(BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
                false, 36, () -> false),
            "phone with no remaining strong biometric needs no guard after a sensor downgrade");
        expectInvalid(() -> AndroidApprovalKeys.needsGuard(unavailable, false, 33, () -> false));
        expectInvalid(() -> AndroidApprovalKeys.needsGuard(noneEnrolled, true, 32, () -> {
            throw new InvalidKeyException("Biometric enrollment probe failed");
        }));
    }

    private static void checkVector(String[] fields) throws Exception {
        byte[] bytes = HexFormat.of().parseHex(fields[1]);
        byte[] spki = Base64.getDecoder().decode(fields[2]);
        byte[] signature = Base64.getDecoder().decode(fields[4]);
        var key = LocalKeyRegistration.decodePublicKey(spki);
        check(fields[3].equals(LocalKeyRegistration.keyId(spki)), "wrong approval key ID");
        ApprovalFrame frame = ApprovalFrame.parse(bytes);
        check(Arrays.equals(frame.signingBytes(), bytes), "frame bytes changed");
        check(!frame.isCurrent(ISSUED_AT - 1) && frame.isCurrent(ISSUED_AT) && frame.isCurrent(ISSUED_AT + 59_999)
            && !frame.isCurrent(ISSUED_AT + 60_000), "exclusive expiry");
        check(LocalKeyRegistration.verifySignature(key, frame.signingBytes(), signature), "valid signature refused");
        String json = new String(bytes, StandardCharsets.UTF_8);
        String newElement = json.replace("\"ref\":\"e17\"", "\"ref\":\"e18\"");
        assertRejected(newElement);
        check(!LocalKeyRegistration.verifySignature(key, frameWithUpdatedDigest(newElement).signingBytes(), signature),
            "changed target verified");
        var copy = frame.signingBytes();
        copy[0] = 0;
        check(Arrays.equals(bytes, frame.signingBytes()), "returned bytes were mutable");
        bytes[0] = 0;
        check(frame.signingBytes()[0] == '{', "caller mutated frame");

        switch (fields[0]) {
            case "order" -> checkOrder(json, key, signature);
            case "code" -> {
                long received = ISSUED_AT - 599_995;
                var nearExpiry = frameWithUpdatedDigest(json.replace("1796490000000", Long.toString(received)));
                check(nearExpiry.isCurrent(ISSUED_AT + 4) && !nearExpiry.isCurrent(ISSUED_AT + 5), "SMS code expiry");
                rejectWithUpdatedDigest(json.replace("\"receivedAtMs\":", "\"code\":\"synthetic\",\"receivedAtMs\":"));
            }
            case "password" -> rejectWithUpdatedDigest(json.replace("\"details\":{}", "\"details\":{\"password\":\"synthetic\"}"));
            case "account-change" -> {
                String masked = json.replace("\"masked\":false", "\"masked\":true").replace(",\"value\":\"Off\"", "");
                rejectWithUpdatedDigest(masked);
                frameWithUpdatedDigest(masked.replace(",\"sessionId\":", ",\"requestCommitment\":\"" + "c".repeat(64) + "\",\"sessionId\":"));
            }
            case "send" -> check(!LocalKeyRegistration.verifySignature(key,
                frameWithUpdatedDigest(json.replace("reader@example.test", "other@example.test")).signingBytes(), signature),
                "changed recipient verified");
            default -> { /* All other actions use the common vector checks. */ }
        }
    }

    private static void checkOrder(String json, java.security.interfaces.ECPublicKey key, byte[] signature) throws Exception {
        String fixtureHost = "checkout.fixture.invalid";
        var order = frameWithUpdatedDigest(json.replace(fixtureHost, "amazon.in"));
        check(order.promptTitle().equals("Approve: place order on amazon.in"), "order prompt title");
        var longHost = frameWithUpdatedDigest(json.replace(fixtureHost, "a".repeat(60) + ".example"));
        check(longHost.promptTitle().equals("Approve: place order") && longHost.promptSite().endsWith(".example"),
            "long site subtitle");
        check(!LocalKeyRegistration.verifySignature(key,
            frameWithUpdatedDigest(json.replace("₹1,234.50", "₹1,234.51")).signingBytes(), signature), "changed total verified");
        assertRejected(json + "\n");
        assertRejected(json.replace("\"version\":1", "\"version\":1,\"version\":1"));
        assertRejected(json.replace("₹1,234.50", "\\ud800"));
        assertRejected(json.replace("1796490060123", "1796490060124"));
        assertRejected(json.replace("1796490000123", "1.79649e12"));
        assertRejected(json.replace("\"version\":1", "\"version\":9007199254740992"));
        rejectWithUpdatedDigest(json.replace(fixtureHost, fixtureHost + ":443"));
        rejectWithUpdatedDigest(json.replace(fixtureHost, fixtureHost + "@other.example"));
        rejectWithUpdatedDigest(json.replace("\"order\"", "\"pay\""));
        assertRejected(json.replace("\"₹1,234.50\"", "[".repeat(17) + "0" + "]".repeat(17)));
    }

    private static String updateSummaryDigest(String json) throws GeneralSecurityException {
        String field = ",\"summarySha256\":\"";
        int start = json.indexOf("\"summary\":") + "\"summary\":".length();
        int end = json.indexOf(field, start);
        String digest = LocalKeyRegistration.sha256Hex(utf8(json.substring(start, end)));
        int digestStart = end + field.length();
        return json.substring(0, digestStart) + digest + json.substring(digestStart + 64);
    }

    private static ApprovalFrame frameWithUpdatedDigest(String json) throws GeneralSecurityException {
        return ApprovalFrame.parse(utf8(updateSummaryDigest(json)));
    }

    private static void rejectWithUpdatedDigest(String json) throws GeneralSecurityException {
        assertRejected(updateSummaryDigest(json));
    }

    private static void checkCancellation() {
        var queue = new ArrayDeque<Runnable>();
        var results = new ArrayList<ApprovalSigner.Result>();
        var request = new ApprovalSigningRequest(queue::add, results::add);
        check(request.isPending(), "new signing request is terminal");
        request.cancel();
        request.finish(new ApprovalSigner.Signed("late", new byte[]{1}));
        request.finish(ApprovalSigner.Refusal.REENROLLMENT_REQUIRED);
        request.cancel();
        check(!request.isPending() && queue.size() == 1 && results.isEmpty(), "cancellation queued more than once");
        queue.remove().run();
        check(results.equals(List.of(ApprovalSigner.Refusal.DECLINED)), "cancellation did not return declined");

        results.clear();
        byte[] der = {1};
        var proof = new ApprovalSigner.Signed("key", der);
        der[0] = 2;
        proof.signatureDer()[0] = 3;
        check(proof.signatureDer()[0] == 1, "signature DER bytes were mutable");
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

    private static void checkRegistration(Path directory) throws Exception {
        var pairs = KeyPairGenerator.getInstance("EC");
        pairs.initialize(new ECGenParameterSpec("secp256r1"));
        var device = pairs.generateKeyPair().getPublic().getEncoded();
        var approval = pairs.generateKeyPair().getPublic().getEncoded();
        var replacement = pairs.generateKeyPair().getPublic().getEncoded();
        var other = pairs.generateKeyPair().getPublic().getEncoded();
        var newest = pairs.generateKeyPair().getPublic().getEncoded();
        var keys = new DeviceKeyGateway.KeyOperations() {
            @Override public byte[] ensurePublicKey() { return device; }
            @Override public byte[] sign(byte[] payload) { throw new AssertionError("Registration tried to sign"); }
        };
        String approvalKey = AppDevicePublicKey.encode(approval);
        String replacementKey = AppDevicePublicKey.encode(replacement);
        String otherKey = AppDevicePublicKey.encode(other);
        String newestKey = AppDevicePublicKey.encode(newest);
        String rootKey = AppDevicePublicKey.encode(device);
        var client = new RegistrationFixture(rootKey);
        var gateway = new DeviceKeyGateway(true, keys, client);
        var otherGateway = new DeviceKeyGateway(true, keys, client);
        var registration = gateway.register(ACCOUNT, TOKEN, "Fixture phone");
        expectInvalid(() -> otherGateway.registerApprovalKey(registration, TOKEN, approval, 1));
        expectInvalid(() -> gateway.registerApprovalKey(registration, TOKEN, device, 1));
        check(client.submissions.isEmpty(), "invalid registration reached the RPC");

        var unsupported = new DeviceKeyGateway(true, keys, client::register);
        var existing = unsupported.register(ACCOUNT, TOKEN, "Fixture phone");
        try {
            unsupported.registerApprovalKey(existing, TOKEN, approval, 1);
            throw new AssertionError("Enrollment succeeded against a device-only server");
        } catch (IOException expected) {
            check(expected.getMessage().equals("Approval key registration is unavailable"), "unknown failure");
        }

        DeviceKeyGateway.ApprovalKeyCheck current = () -> {};
        var initial = new ApprovalEnrollment(directory, gateway);
        client.loseNextReceipt = true;
        expectFailure(SocketTimeoutException.class, () -> initial.register(registration, TOKEN, approval, current));
        var enrollmentId = client.enrollmentId;
        var restarted = new ApprovalEnrollment(directory, gateway);
        var retry = restarted.register(registration, TOKEN, approval, current);
        var first = new Submission(approvalKey, 1);
        check(retry.revision() == 1 && retry.enrollmentId().equals(enrollmentId), "retry changed the first enrollment");
        check(client.submissions.equals(List.of(first, first)), "retry must reuse the pending key and revision");

        var rotated = restarted.register(registration, TOKEN, replacement, current);
        check(rotated.revision() == 2 && !rotated.enrollmentId().equals(enrollmentId), "rotation did not advance enrollment");
        check(client.submissions.get(2).equals(new Submission(replacementKey, 2)), "wrong replacement key or revision");

        int beforeInvalid = client.submissions.size();
        expectFailure(ApprovalEnrollmentRequiredException.class,
            () -> restarted.register(registration, TOKEN, approval, () -> { throw new ApprovalEnrollmentRequiredException(); }));
        check(client.submissions.size() == beforeInvalid, "a superseded local key reached Core");

        // Another enrollment wins after the client chooses revision 3.
        client.beforeNextPost = () -> client.advance(otherKey, 3);
        var recovered = restarted.register(registration, TOKEN, newest, current);
        check(recovered.revision() == 4 && client.active.equals(new DeviceKeyGateway.ActiveApproval(4, newestKey)),
            "stale revision did not recover against the active server enrollment");
        check(client.submissions.subList(beforeInvalid, client.submissions.size()).equals(
            List.of(new Submission(newestKey, 3), new Submission(newestKey, 4))), "stale recovery did not keep the same key");

        // A request can succeed at Core while the local key is invalidated.
        var invalidated = new AtomicBoolean();
        client.onReceipt = () -> invalidated.set(true);
        expectFailure(ApprovalEnrollmentRequiredException.class, () -> restarted.register(registration, TOKEN, newest, () -> {
            if (invalidated.get()) throw new ApprovalEnrollmentRequiredException();
        }));
        check(invalidated.get(), "the request did not reach the receipt delivery race");

        checkInterruptedRotation(directory, keys, rootKey, approval, replacement);
    }

    private static void checkInterruptedRotation(Path directory, DeviceKeyGateway.KeyOperations keys, String rootKey,
            byte[] approval, byte[] replacement) throws Exception {
        String approvalKey = AppDevicePublicKey.encode(approval);
        String replacementKey = AppDevicePublicKey.encode(replacement);
        for (boolean committed : new boolean[]{false, true}) {
            var client = new RegistrationFixture(rootKey);
            client.loseNextPost = !committed;
            client.loseNextReceipt = committed;
            var gateway = new DeviceKeyGateway(true, keys, client);
            var registration = gateway.register(ACCOUNT, TOKEN, "Fixture phone");
            var state = Files.createDirectory(directory.resolve(committed ? "committed" : "uncommitted"));
            var initial = new ApprovalEnrollment(state, gateway);
            expectFailure(SocketTimeoutException.class, () -> initial.register(registration, TOKEN, approval, () -> {}));
            var restarted = new ApprovalEnrollment(state, gateway);
            var rotated = restarted.register(registration, TOKEN, replacement, () -> {});
            long revision = committed ? 2 : 1;
            check(rotated.revision() == revision, "replacement used the wrong revision after an ambiguous timeout");
            check(client.submissions.equals(List.of(new Submission(approvalKey, 1), new Submission(replacementKey, revision))),
                "replacement did not reconcile the pending revision before retrying");
            expectFailure(DeviceKeyGateway.StaleApprovalEnrollmentException.class,
                () -> gateway.registerApprovalKey(registration, TOKEN, approval, 1));
            check(client.active.approvalKey().equals(replacementKey), "late old request displaced the active replacement");
        }
    }

    private static void expectInvalid(Checked check) throws Exception {
        expectFailure(InvalidKeyException.class, check);
    }

    private static void expectFailure(Class<? extends Exception> type, Checked check) throws Exception {
        try {
            check.run();
        } catch (Exception error) {
            if (type.isInstance(error)) return;
            throw error;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    @FunctionalInterface
    private interface Checked { void run() throws GeneralSecurityException, IOException; }

    private record Submission(String key, long revision) {}

    /** The OS-L40 revision and retry rules, with explicit failure points around the write. */
    private static final class RegistrationFixture implements DeviceKeyGateway.RegistrationClient {
        private final String rootKey;
        private final List<Submission> submissions = new ArrayList<>();
        private DeviceKeyGateway.ActiveApproval active;
        private UUID enrollmentId;
        private boolean loseNextPost;
        private boolean loseNextReceipt;
        private Runnable beforeNextPost = () -> {};
        private Runnable onReceipt = () -> {};

        RegistrationFixture(String rootKey) {
            this.rootKey = rootKey;
        }

        @Override public UUID register(UUID account, String token, String key, String label) {
            check(account.equals(ACCOUNT) && token.equals(TOKEN), "device registration session");
            check(key.equals(rootKey) && label.equals("Fixture phone"), "A5 registration changed");
            return DEVICE;
        }

        @Override public DeviceKeyGateway.ActiveApproval activeApproval(UUID account, String token, UUID deviceId) {
            check(account.equals(ACCOUNT) && token.equals(TOKEN) && deviceId.equals(DEVICE), "active approval owner and device");
            return active;
        }

        @Override public UUID registerApproval(UUID account, String token, UUID deviceId, String deviceKey,
                String approvalKey, long revision) throws IOException {
            check(account.equals(ACCOUNT) && token.equals(TOKEN), "approval registration session");
            check(deviceId.equals(DEVICE) && deviceKey.equals(rootKey), "approval parent device");
            submissions.add(new Submission(approvalKey, revision));
            if (loseNextPost) {
                loseNextPost = false;
                throw new SocketTimeoutException("Fixture lost the request before the RPC committed");
            }
            beforeNextPost.run();
            beforeNextPost = () -> {};
            long activeRevision = active == null ? 0 : active.revision();
            if (revision == activeRevision + 1) {
                advance(approvalKey, revision);
            } else if (active == null || revision != activeRevision || !active.approvalKey().equals(approvalKey)) {
                throw new DeviceKeyGateway.StaleApprovalEnrollmentException();
            }
            if (loseNextReceipt) {
                loseNextReceipt = false;
                throw new SocketTimeoutException("Fixture lost the receipt after the RPC committed");
            }
            onReceipt.run();
            return enrollmentId;
        }

        private void advance(String approvalKey, long revision) {
            active = new DeviceKeyGateway.ActiveApproval(revision, approvalKey);
            enrollmentId = UUID.nameUUIDFromBytes(utf8(approvalKey + ":" + revision));
        }
    }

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
