package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.security.keystore.UserNotAuthenticatedException;
import android.util.Base64;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.UnrecoverableKeyException;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.mymayankyadav.lemma.gateway.keys.AndroidDeviceKeys.DEVICE_ALIAS;
import static io.github.mymayankyadav.lemma.gateway.keys.AndroidDeviceKeys.KEYSTORE;
import static io.github.mymayankyadav.lemma.gateway.keys.AndroidDeviceKeys.RULES_ALIAS;
import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.Purpose.DEVICE_RESULT;
import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.Purpose.RULES;
import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.VERSION;

public final class KeyInstrumentation extends Instrumentation {
    private static final String RULES_DEFAULTS_REVISION = "3b3efeb237e7c9c4b19e6d996d2b48b59bfab1a86acc5f33c0a41c14732af103";
    private static final String RULES_OWNER = "owner-a5-fixture";
    private static final String LEGACY_KEYSTORE_EXCEPTION = "android.security.KeyStoreException";
    private String mode;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        mode = arguments.getString("mode", "no-lock");
        start();
    }

    @Override
    public void onStart() {
        try {
            runChecks();
            status("A5_PASS " + mode);
            finish(Activity.RESULT_OK, new Bundle());
        } catch (Throwable e) {
            var trace = new StringWriter();
            e.printStackTrace(new PrintWriter(trace));
            status("A5_FAIL " + mode + "\n" + trace);
            finish(Activity.RESULT_CANCELED, new Bundle());
        }
    }

    private void runChecks() throws Exception {
        var context = getTargetContext();
        require("io.github.mymayankyadav.lemma.a5fixture".equals(context.getPackageName()), "Fixture UID only");
        var keys = new AndroidDeviceKeys(context, true);
        var disabledKeys = new AndroidDeviceKeys(context);
        var store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        if ("no-lock".equals(mode)) {
            expectInvalid(disabledKeys::ensureDeviceKey, "Disabled device setup");
            expectInvalid(disabledKeys::ensureRulesKey, "Disabled rules setup");
            expectInvalid(() -> disabledKeys.signDeviceResult(new byte[]{1}), "Disabled device signing");
            require(!store.containsAlias(DEVICE_ALIAS) && !store.containsAlias(RULES_ALIAS),
                "Disabled key operations created an alias");
            expectInvalid(() -> keys.signDeviceResult(new byte[]{1}), "Missing device alias");
        }
        var device = keys.ensureDeviceKey();
        var deviceKey = (PrivateKey) store.getKey(DEVICE_ALIAS, null);
        require(deviceKey.getEncoded() == null && deviceKey.getFormat() == null, "Device key export");
        require(!keyInfo(deviceKey).isUserAuthenticationRequired(), "Device key metadata");
        require(Arrays.equals(device.spki(), keys.ensureDeviceKey().spki()), "Device SPKI changed across ensure");
        status("A5_DEVICE level=" + device.securityLevel() + " strongbox_feature="
            + context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE));

        var signed = RegistrationInstrumentationChecks.run(keys);
        byte[] resultPayload = SignedDeviceResult.signingPayload(signed.context(), signed.resultUtf8());
        byte[] signature = signed.signatureDer();
        var verifier = new LocalKeyRegistration();
        verifier.register(VERSION, DEVICE_RESULT, device.spki());
        verifier.register(VERSION, DEVICE_RESULT, device.spki());
        require(verifier.verifyDeviceResult(VERSION, resultPayload, signature), "Device signature");
        require(!verifier.verifyDeviceResult(VERSION, changed(resultPayload), signature), "Changed payload accepted");
        require(!verifier.verifyDeviceResult(2, resultPayload, signature), "Wrong version accepted");
        require(!verifier.verifyDeviceResult(VERSION, resultPayload, Arrays.copyOf(signature, signature.length + 1)),
            "Trailing DER accepted");
        require(!verifier.verifyDeviceResult(VERSION, resultPayload, new byte[]{0x30, 6, 2, 1, 0, 2, 1, 1}),
            "Zero DER scalar accepted");
        expectInvalid(() -> verifier.register(VERSION, RULES, new byte[]{0x30, 0}), "Malformed SPKI");
        expectInvalid(() -> verifier.register(VERSION, RULES, device.spki()), "Key reuse across purposes");
        status("A5_VECTOR purpose=device spki=" + base64(device.spki()) + " payload=" + base64(resultPayload)
            + " signature=" + base64(signature));

        boolean secure = context.getSystemService(KeyguardManager.class).isDeviceSecure();
        switch (mode) {
            case "no-lock", "after-clear" -> {
                require(!secure, "Mode requires no credential");
                expectInvalid(keys::ensureRulesKey, "Rules setup without secure lock");
                if ("no-lock".equals(mode)) {
                    require(!store.containsAlias(RULES_ALIAS), "Rules alias created without secure lock");
                    status("A5_RULES_REFUSED no_lock");
                } else {
                    var rulesKey = loadRulesKeyAfterClear(store);
                    if (rulesKey != null) {
                        requireUnauthenticatedRefusal(rulesKey,
                            rulesStatement("unavailable-key", RULES_OWNER, Instant.now().getEpochSecond()), "after_lock_clear");
                    } else {
                        status("A5_RULES_ALIAS_UNAVAILABLE after_lock_clear");
                    }
                    require(runPrompt(keys, rulesStatement("unavailable-key", RULES_OWNER, Instant.now().getEpochSecond()),
                        false, true) == null, "Rules prompted or signed after lock clear");
                    status("A5_RULES_REFUSED after_lock_clear");
                }
            }
            case "secured", "prompt" -> {
                require(secure, "Mode requires a disposable secure lock");
                var rules = keys.ensureRulesKey();
                require(!Arrays.equals(device.spki(), rules.spki()), "Aliases share a public key");
                require(Arrays.equals(rules.spki(), keys.ensureRulesKey().spki()), "Rules SPKI changed across ensure");
                var rulesKey = (PrivateKey) store.getKey(RULES_ALIAS, null);
                require(rulesKey.getEncoded() == null && rulesKey.getFormat() == null, "Rules key export");
                var info = keyInfo(rulesKey);
                require(info.isUserAuthenticationRequired(), "Rules auth requirement lost");
                int timeout = info.getUserAuthenticationValidityDurationSeconds();
                require(timeout == -1 || timeout == 0, "Rules key has an unexpected authentication timeout");
                require(info.getUserAuthenticationType()
                    == (KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL),
                    "Wrong rules authenticator policy");
                status("A5_RULES_POLICY per_use=true timeout_metadata=" + timeout
                    + " biometric_or_credential=true level=" + rules.securityLevel()
                    + " hardware_auth=" + rules.hardwareEnforcedAuthentication());
                long now = Instant.now().getEpochSecond();
                var statement = rulesStatement(rules.keyId(), RULES_OWNER, now);
                requireUnauthenticatedRefusal(rulesKey, statement, "without_prompt");
                require(!verifier.verifyRules(statement, base64(signature)), "Unregistered rules purpose accepted");
                verifier.register(VERSION, RULES, rules.spki());
                require(!verifier.verifyRules(statement, base64(signature)), "Device signature accepted as rules");
                var wrongKey = new LocalKeyRegistration();
                wrongKey.register(VERSION, DEVICE_RESULT, rules.spki());
                require(!wrongKey.verifyDeviceResult(VERSION, resultPayload, signature), "Wrong registration accepted");
                expectInvalid(() -> verifier.register(VERSION, DEVICE_RESULT, rules.spki()), "Registration replacement");
                // A signature under the same public key also has to match its encoded purpose.
                var otherPurpose = new LocalKeyRegistration();
                otherPurpose.register(VERSION, RULES, device.spki());
                require(!otherPurpose.verifyRules(statement, base64(signature)), "Purpose was not authenticated");
                if ("secured".equals(mode)) {
                    requireImmediateRulesRefusals(disabledKeys, keys, statement, now);
                    require(runPrompt(keys, statement, true, false) == null, "Cancelled authentication signed");
                    status("A5_RULES_REFUSED cancelled");
                } else {
                    String rulesSignature = runPrompt(keys, statement, false, false);
                    require(rulesSignature != null, "System prompt did not return a signature");
                    require(verifier.verifyRules(statement, rulesSignature), "Rules signature did not verify");
                    require(!verifier.verifyRules(rulesStatement(rules.keyId(), "other-owner", now), rulesSignature),
                        "Changed rules owner accepted");
                    var sameKeyOtherPurpose = new LocalKeyRegistration();
                    sameKeyOtherPurpose.register(VERSION, DEVICE_RESULT, rules.spki());
                    require(!sameKeyOtherPurpose.verifyDeviceResult(VERSION, statement.signingBytes(),
                            Base64.decode(rulesSignature, Base64.DEFAULT)),
                        "Rules signature accepted for other purpose under the same key");
                    status("A5_VECTOR purpose=rules spki=" + base64(rules.spki())
                        + " payload=" + base64(statement.signingBytes()) + " signature=" + rulesSignature);
                    requireUnauthenticatedRefusal(rulesKey, statement, "after_success_new_operation");
                }
            }
            default -> throw new AssertionError("Unknown fixture mode");
        }
        status("A5_VERIFIER altered_payload wrong_key wrong_purpose wrong_version malformed_der malformed_spki");
    }

    private static RulesRelaxationStatement rulesStatement(String keyId, String ownerId, long now) {
        return new RulesRelaxationStatement(keyId, ownerId, "phone-a5-fixture", "session-a5-fixture", "a".repeat(64),
            RULES_DEFAULTS_REVISION, "https://general.fixture.invalid", RulesRelaxationStatement.Action.READ,
            RulesRelaxationStatement.Preset.STANDARD, RulesRelaxationStatement.Decision.SESSION_ONLY,
            RulesRelaxationStatement.Decision.ALLOW, now - 30, now + 240);
    }

    private void requireImmediateRulesRefusals(AndroidDeviceKeys disabledKeys, AndroidDeviceKeys keys,
            RulesRelaxationStatement statement, long now) {
        var intent = new Intent(getTargetContext(), KeyFixtureActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        var activity = (KeyFixtureActivity) startActivitySync(intent);
        runOnMainSync(() -> {
            try {
                requireImmediateRefusal(disabledKeys, activity, statement, new CancellationSignal());
                requireImmediateRefusal(keys, activity, rulesStatement(statement.keyId(), RULES_OWNER, now - 300),
                    new CancellationSignal());
                requireImmediateRefusal(keys, activity, rulesStatement("other-key", RULES_OWNER, now), new CancellationSignal());
                var cancelled = new CancellationSignal();
                cancelled.cancel();
                requireImmediateRefusal(keys, activity, statement, cancelled);
                var cancelledDuringSetup = new CancellationSignal();
                activity.cancelAtBiometricServiceLookup = cancelledDuringSetup;
                requireImmediateRefusal(keys, activity, statement, cancelledDuringSetup);
                require(activity.cancelAtBiometricServiceLookup == null, "Biometric lookup did not trigger cancellation");
                activity.finish();
                requireImmediateRefusal(keys, activity, statement, new CancellationSignal());
            } finally {
                activity.finish();
            }
        });
        status("A5_RULES_REFUSED disabled expired wrong_key pre_cancelled cancelled_during_setup finishing_activity");
    }

    private void requireImmediateRefusal(AndroidDeviceKeys keys, Activity activity, RulesRelaxationStatement statement,
            CancellationSignal cancellation) {
        var refused = new AtomicInteger();
        try {
            keys.authenticateAndSignRules(activity, statement, cancellation, new AndroidDeviceKeys.RulesResult() {
                @Override
                public void signed(String signatureBase64) {
                    throw new AssertionError("Unexpected rules signature");
                }

                @Override
                public void refused() {
                    refused.incrementAndGet();
                }
            });
            require(refused.get() == 1, "Rules call did not refuse immediately");
        } finally {
            cancellation.cancel();
        }
    }

    private String runPrompt(AndroidDeviceKeys keys, RulesRelaxationStatement statement, boolean cancel,
            boolean immediate) throws InterruptedException {
        var intent = new Intent(getTargetContext(), KeyFixtureActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        var activity = startActivitySync(intent);
        var cancellation = new CancellationSignal();
        var result = new AtomicReference<String>();
        var callbacks = new AtomicInteger();
        var cancelledAtRefusal = new AtomicBoolean();
        var completed = new CountDownLatch(1);
        try {
            runOnMainSync(() -> {
                keys.authenticateAndSignRules(activity, statement, cancellation, new AndroidDeviceKeys.RulesResult() {
                    @Override
                    public void signed(String signature) {
                        result.set(signature);
                        callbacks.incrementAndGet();
                        completed.countDown();
                    }

                    @Override
                    public void refused() {
                        cancelledAtRefusal.set(cancellation.isCanceled());
                        callbacks.incrementAndGet();
                        completed.countDown();
                    }
                });
                if (immediate) require(callbacks.get() == 1, "Rules call did not refuse immediately");
                if (cancel) {
                    new Handler(Looper.getMainLooper()).postDelayed(cancellation::cancel, 1000);
                }
            });
            require(completed.await(100, TimeUnit.SECONDS), "No terminal authentication result");
            require(callbacks.get() == 1, "Repeated authentication callback");
            if (cancel) require(cancelledAtRefusal.get(), "Rules refused before the live cancellation signal");
            return result.get();
        } finally {
            runOnMainSync(() -> {
                cancellation.cancel();
                activity.finish();
            });
        }
    }

    private void requireUnauthenticatedRefusal(PrivateKey key, RulesRelaxationStatement statement, String scenario) throws Exception {
        try {
            var signer = Signature.getInstance(LocalKeyRegistration.SIGNATURE);
            signer.initSign(key);
            signer.update(statement.signingBytes());
            signer.sign();
        } catch (GeneralSecurityException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (authenticationRequired(cause)
                        || ("after_lock_clear".equals(scenario) && cause instanceof KeyPermanentlyInvalidatedException)) {
                    status("A5_KEYSTORE_REFUSED " + scenario + " " + cause.getClass().getSimpleName());
                    return;
                }
            }
            throw e;
        }
        throw new AssertionError("Keystore permitted unprompted rules signing: " + scenario);
    }

    private static PrivateKey loadRulesKeyAfterClear(KeyStore store) throws GeneralSecurityException {
        try {
            return (PrivateKey) store.getKey(RULES_ALIAS, null);
        } catch (UnrecoverableKeyException failure) {
            // Android 11 reports UNINITIALIZED when the removed credential makes this alias inaccessible.
            Throwable cause = failure.getCause();
            if (Build.VERSION.SDK_INT == 30 && "Failed to obtain information about key".equals(failure.getMessage())
                    && cause != null && LEGACY_KEYSTORE_EXCEPTION.equals(cause.getClass().getName())
                    && "Keystore not initialized".equals(cause.getMessage())) {
                return null;
            }
            throw failure;
        }
    }

    private static boolean authenticationRequired(Throwable cause) {
        if (cause instanceof UserNotAuthenticatedException) return true;
        if (Build.VERSION.SDK_INT >= 33) {
            return cause instanceof android.security.KeyStoreException keystoreFailure
                && keystoreFailure.getNumericErrorCode()
                    == android.security.KeyStoreException.ERROR_USER_AUTHENTICATION_REQUIRED;
        }
        // Legacy AOSP wraps the hidden Keystore exception with one of these exact authorization messages.
        if (!LEGACY_KEYSTORE_EXCEPTION.equals(cause.getClass().getName())) return false;
        String reason = cause.getMessage();
        return "Operation requires authorization".equals(reason) || "User authentication required".equals(reason)
            || "Key user not authenticated".equals(reason);
    }

    private KeyInfo keyInfo(PrivateKey key) throws GeneralSecurityException {
        return KeyFactory.getInstance("EC", KEYSTORE).getKeySpec(key, KeyInfo.class);
    }

    private static byte[] changed(byte[] payload) {
        byte[] result = payload.clone();
        result[0] ^= 1;
        return result;
    }

    private static String base64(byte[] value) {
        return Base64.encodeToString(value, Base64.NO_WRAP);
    }

    private static void expectInvalid(ThrowingOperation work, String scenario) throws Exception {
        try {
            work.run();
        } catch (InvalidKeyException | java.security.spec.InvalidKeySpecException expected) {
            return;
        }
        throw new AssertionError("Expected rejection: " + scenario);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private void status(String line) {
        var data = new Bundle();
        data.putString("stream", line + "\n");
        sendStatus(0, data);
    }

    @FunctionalInterface
    private interface ThrowingOperation {
        void run() throws Exception;
    }
}
