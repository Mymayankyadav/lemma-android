package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Intent;
import android.hardware.biometrics.BiometricManager;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.mymayankyadav.lemma.gateway.keys.AndroidApprovalKeys.APPROVAL_ALIAS;
import static io.github.mymayankyadav.lemma.gateway.keys.AndroidApprovalKeys.BIOMETRIC;
import static io.github.mymayankyadav.lemma.gateway.keys.AndroidApprovalKeys.CREDENTIAL;
import static io.github.mymayankyadav.lemma.gateway.keys.AndroidApprovalKeys.GUARD_ALIAS;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Interactive checks on the disposable, offline A5 fixture UID. */
public final class ApprovalInstrumentation extends Instrumentation {
    private static final UUID ACCOUNT = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID DEVICE = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final String TOKEN = "fixture-approval-token";
    private String mode;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        mode = arguments.getString("mode", "no-lock");
        start();
    }

    @Override public void onStart() {
        var result = new Bundle();
        try {
            runChecks();
            result.putString("stream", "\nA18_PASS " + mode + "\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable e) {
            result.putString("stream", "\nA18_FAIL " + mode + "\n" + android.util.Log.getStackTraceString(e) + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void runChecks() throws Exception {
        var context = getTargetContext();
        check("io.github.mymayankyadav.lemma.a5fixture".equals(context.getPackageName()), "Fixture UID only");
        var fixtureDirectory = context.getNoBackupFilesDir().toPath();
        var activeReceipt = fixtureDirectory.resolve("fixture-a18-active-enrollment");
        var a5Keys = new AndroidDeviceKeys(context, true);
        var devices = new DeviceKeyGateway(true, a5Keys, new DeviceKeyGateway.RegistrationClient() {
            @Override public UUID register(UUID account, String token, String publicKey, String label) {
                check(ACCOUNT.equals(account) && TOKEN.equals(token), "wrong registration session");
                check(label.equals("Fixture phone") && publicKey.startsWith("p256v1:"), "wrong A5 registration");
                return DEVICE;
            }

            @Override public DeviceKeyGateway.ActiveApproval activeApproval(UUID account, String token, UUID deviceId)
                    throws IOException {
                check(ACCOUNT.equals(account) && TOKEN.equals(token) && DEVICE.equals(deviceId), "wrong approval session");
                return readActiveApproval(activeReceipt);
            }

            @Override public UUID registerApproval(UUID account, String token, UUID deviceId, String deviceKey,
                    String approvalKey, long revision) throws IOException {
                check(ACCOUNT.equals(account) && TOKEN.equals(token), "wrong approval session");
                check(DEVICE.equals(deviceId) && deviceKey.startsWith("p256v1:"), "approval did not bind its device");
                check(approvalKey.startsWith("p256v1:") && !approvalKey.equals(deviceKey), "wrong approval key");
                var active = readActiveApproval(activeReceipt);
                long currentRevision = active == null ? 0 : active.revision();
                if (revision == currentRevision + 1) {
                    Files.write(activeReceipt, List.of(Long.toString(revision), approvalKey), UTF_8);
                } else if (active == null || revision != currentRevision || !approvalKey.equals(active.approvalKey())) {
                    throw new DeviceKeyGateway.StaleApprovalEnrollmentException();
                }
                return receiptId(approvalKey, revision);
            }
        });
        var device = devices.register(ACCOUNT, TOKEN, "Fixture phone");
        var gateway = new ApprovalKeyGateway(context, devices, true);
        var store = AndroidDeviceKeys.openStore();
        var previousKey = fixtureDirectory.resolve("fixture-a18-previous-key");
        boolean strong = context.getSystemService(BiometricManager.class)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS;
        boolean hasLock = context.getSystemService(KeyguardManager.class).isDeviceSecure();

        switch (mode) {
            case "no-lock" -> {
                check(!hasLock, "remove the fixture's credential first");
                expect(IllegalStateException.class, () -> new ApprovalKeyGateway(context, devices).enroll(device, TOKEN));
                expect(java.security.InvalidKeyException.class, () -> gateway.enroll(device, TOKEN));
                check(!store.containsAlias(APPROVAL_ALIAS), "approval alias exists without a secure lock");
                RegistrationInstrumentationChecks.checkApprovalTransport();
            }
            case "credential" -> {
                check(hasLock && !strong, "fixture needs a PIN and no strong biometrics");
                var registration = gateway.enroll(device, TOKEN);
                checkKey(store, CREDENTIAL, registration);
                var retry = gateway.enroll(device, TOKEN);
                check(registration.revision() == 1 && sameEnrollment(registration, retry), "retry changed the first enrollment");
                check(!store.containsAlias(GUARD_ALIAS), "credential-only setup created a biometric guard");
                Files.write(previousKey, registration.publicKeySpki());
            }
            case "first-biometric", "biometric-change", "all-biometrics-removed" -> {
                check(hasLock && strong == !mode.equals("all-biometrics-removed"), "unexpected fixture enrollment state");
                byte[] oldKey = Files.readAllBytes(previousKey);
                long oldRevision = readActiveApproval(activeReceipt).revision();
                if (mode.equals("biometric-change")) {
                    var guard = AndroidDeviceKeys.loadPrivateKey(store, GUARD_ALIAS);
                    var probe = java.security.Signature.getInstance(LocalKeyRegistration.SIGNATURE);
                    expect(KeyPermanentlyInvalidatedException.class, () -> probe.initSign(guard));
                }
                expect(ApprovalEnrollmentRequiredException.class, () -> gateway.enroll(device, TOKEN));
                check(!store.containsAlias(APPROVAL_ALIAS), "invalidated approval signing key still exists");
                expect(ApprovalEnrollmentRequiredException.class, () -> gateway.enroll(device, TOKEN));
                var replacement = gateway.reenroll(device, TOKEN);
                check(!Arrays.equals(oldKey, replacement.publicKeySpki()), "re-enrollment retained the invalidated key");
                check(replacement.revision() == oldRevision + 1, "re-enrollment did not advance the revision");
                var local = new AndroidApprovalKeys(context);
                expect(ApprovalEnrollmentRequiredException.class,
                    () -> local.requireCurrent(LocalKeyRegistration.decodePublicKey(oldKey)));
                checkKey(store, strong ? BIOMETRIC | CREDENTIAL : CREDENTIAL, replacement);
                if (strong) AndroidDeviceKeys.checkedSigningKey(AndroidDeviceKeys.loadPrivateKey(store, GUARD_ALIAS),
                    GUARD_ALIAS, BIOMETRIC);
                Files.write(previousKey, replacement.publicKeySpki());
            }
            case "partial-biometric-removal" -> {
                check(hasLock && strong, "keep one enrolled strong biometric and the credential");
                var active = readActiveApproval(activeReceipt);
                check(active != null && active.revision() >= 3, "run biometric-change before removing one template");
                byte[] oldKey = Files.readAllBytes(previousKey);
                new AndroidApprovalKeys(context).requireCurrent(LocalKeyRegistration.decodePublicKey(oldKey));
                var unchanged = gateway.enroll(device, TOKEN);
                check(Arrays.equals(oldKey, unchanged.publicKeySpki()) && unchanged.revision() == active.revision(),
                    "partial removal changed the approval enrollment");
                AndroidDeviceKeys.checkedSigningKey(AndroidDeviceKeys.loadPrivateKey(store, GUARD_ALIAS), GUARD_ALIAS, BIOMETRIC);
                checkKey(store, BIOMETRIC | CREDENTIAL, unchanged);
            }
            case "prompt-cancel", "prompt-sign" -> {
                check(hasLock, "fixture needs a secure lock");
                var registration = gateway.enroll(device, TOKEN);
                var frame = frame(System.currentTimeMillis());
                var outcome = runPrompt(gateway, registration, frame);
                if (mode.equals("prompt-cancel")) {
                    check(outcome == ApprovalSigner.Refusal.DECLINED, "system prompt cancellation was not declined");
                } else {
                    check(outcome instanceof ApprovalSigner.Signed, "the system prompt did not authorize a signature");
                    var signed = (ApprovalSigner.Signed) outcome;
                    check(signed.keyId().equals(registration.keyId()), "signature used a different key");
                    check(LocalKeyRegistration.verifySignature(registration.publicKey(), frame.signingBytes(),
                        signed.signatureDer()), "invalid signature from the system prompt");
                    checkKey(store, store.containsAlias(GUARD_ALIAS) ? BIOMETRIC | CREDENTIAL : CREDENTIAL, registration);
                }
            }
            default -> throw new AssertionError("Unknown A18 fixture mode: " + mode);
        }
        if (hasLock && store.containsAlias(APPROVAL_ALIAS)) {
            byte[] approval = AndroidDeviceKeys.loadPublicKey(store, APPROVAL_ALIAS).getEncoded();
            check(!Arrays.equals(approval, a5Keys.ensureDeviceKey().spki()), "approval reused the A5 device key");
            check(!Arrays.equals(approval, a5Keys.ensureRulesKey().spki()), "approval reused the A5 rules key");
        }
    }

    private ApprovalSigner.Result runPrompt(ApprovalKeyGateway gateway, ApprovalKeyGateway.Registration registration,
            ApprovalFrame frame) throws IOException, InterruptedException {
        var activity = startActivitySync(new Intent(getTargetContext(), KeyFixtureActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        var worker = Executors.newSingleThreadExecutor();
        var result = new AtomicReference<ApprovalSigner.Result>();
        var cancellation = new AtomicReference<ApprovalSigner.Cancellation>();
        var completed = new CountDownLatch(1);
        var callbacks = new AtomicInteger();
        try {
            runOnMainSync(() -> cancellation.set(gateway.signer(activity, registration, worker).sign(frame, outcome -> {
                result.set(outcome);
                callbacks.incrementAndGet();
                completed.countDown();
            })));
            if (mode.equals("prompt-cancel")) cancelSystemPrompt(completed);
            check(completed.await(30, TimeUnit.SECONDS), "System prompt was not answered in 30 seconds");
            waitForIdleSync();
            check(callbacks.get() == 1, "Duplicate approval callback");
            return result.get();
        } finally {
            runOnMainSync(() -> {
                if (cancellation.get() != null) cancellation.get().cancel();
                activity.finish();
            });
            worker.shutdown();
        }
    }

    private void cancelSystemPrompt(CountDownLatch completed) throws IOException, InterruptedException {
        var automation = getUiAutomation();
        long deadline = SystemClock.uptimeMillis() + 10_000;
        while (SystemClock.uptimeMillis() < deadline && completed.getCount() != 0) {
            try (var display = automation.executeShellCommand("dumpsys window displays");
                    var reader = new BufferedReader(new InputStreamReader(
                        new ParcelFileDescriptor.AutoCloseInputStream(display), UTF_8))) {
                String focus = reader.lines().filter(line -> line.contains("mCurrentFocus=")).findFirst().orElse("");
                if (focus.contains("BiometricPrompt")) {
                    long now = SystemClock.uptimeMillis();
                    check(automation.injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0),
                        true), "could not press Back on the system prompt");
                    check(automation.injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0),
                        true), "could not release Back on the system prompt");
                    return;
                }
            }
            Thread.sleep(200);
        }
        throw new AssertionError("The system prompt did not receive focus before cancellation");
    }

    private static ApprovalFrame frame(long now) throws GeneralSecurityException {
        String summary = "{\"action\":\"order\",\"details\":{\"deliveryLabel\":\"Test address\",\"items\":[\"Fixture mug\"],"
            + "\"paymentLabel\":\"Cash on delivery\",\"total\":\"INR 1.00\"},\"element\":{\"ref\":\"e17\",\"snapshotId\":\"123-456-789:4\"},"
            + "\"origin\":\"https://amazon.in\",\"sessionId\":\"a18-fixture\",\"stepId\":\"test-order\",\"tabId\":\"t1\"}";
        String digest = LocalKeyRegistration.sha256Hex(summary.getBytes(UTF_8));
        String json = "{\"expiresAtMs\":" + (now + 60_000) + ",\"issuedAtMs\":" + now
            + ",\"nonce\":\"000102030405060708090a0b0c0d0e0f\",\"summary\":" + summary + ",\"summarySha256\":\"" + digest
            + "\",\"type\":\"lemma.browser.step-approval\",\"version\":1}";
        return ApprovalFrame.parse(json.getBytes(UTF_8));
    }

    private static void checkKey(KeyStore store, int authentication, ApprovalKeyGateway.Registration registration)
            throws Exception {
        check(registration.approvalRegistrationId().equals(
            receiptId(AppDevicePublicKey.encode(registration.publicKeySpki()), registration.revision())), "wrong approval receipt");
        var key = AndroidDeviceKeys.loadPrivateKey(store, APPROVAL_ALIAS);
        AndroidDeviceKeys.checkedSigningKey(key, APPROVAL_ALIAS, authentication);
        check(key.getEncoded() == null && key.getFormat() == null, "exportable approval private key");
        var signer = java.security.Signature.getInstance(LocalKeyRegistration.SIGNATURE);
        requireFreshAuthentication(() -> {
            signer.initSign(key);
            signer.update(new byte[]{1});
            signer.sign();
        });
    }

    static void requireFreshAuthentication(Attempt sign) throws Exception {
        try {
            sign.run();
        } catch (GeneralSecurityException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (KeyInstrumentation.authenticationRequired(cause)) return;
            }
            throw failure;
        }
        throw new AssertionError("Approval key signed without fresh authentication");
    }

    private static boolean sameEnrollment(ApprovalKeyGateway.Registration first, ApprovalKeyGateway.Registration second) {
        return first.revision() == second.revision() && first.keyId().equals(second.keyId())
            && first.approvalRegistrationId().equals(second.approvalRegistrationId());
    }

    private static DeviceKeyGateway.ActiveApproval readActiveApproval(Path path) throws IOException {
        if (!Files.exists(path)) return null;
        var lines = Files.readAllLines(path, UTF_8);
        return new DeviceKeyGateway.ActiveApproval(Long.parseLong(lines.get(0)), lines.get(1));
    }

    private static UUID receiptId(String approvalKey, long revision) {
        return UUID.nameUUIDFromBytes((approvalKey + ":" + revision).getBytes(UTF_8));
    }

    @FunctionalInterface interface Attempt { void run() throws Exception; }

    private static void expect(Class<? extends Exception> type, Attempt attempt) throws Exception {
        try {
            attempt.run();
        } catch (Exception e) {
            if (type.isInstance(e)) return;
            throw e;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
