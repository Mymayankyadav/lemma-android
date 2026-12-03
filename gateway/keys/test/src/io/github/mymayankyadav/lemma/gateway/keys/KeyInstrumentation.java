package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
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
    private static final byte[] PAYLOAD = "synthetic-a5-rule-or-result".getBytes(StandardCharsets.US_ASCII);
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
        var keys = new AndroidDeviceKeys(context);
        var store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        if ("no-lock".equals(mode)) {
            expectInvalid(() -> keys.signDeviceResult(PAYLOAD), "Missing device alias");
        }
        var device = keys.ensureDeviceKey();
        var deviceKey = (PrivateKey) store.getKey(DEVICE_ALIAS, null);
        require(deviceKey.getEncoded() == null && deviceKey.getFormat() == null, "Device key export");
        require(!keyInfo(deviceKey).isUserAuthenticationRequired(), "Device key metadata");
        require(Arrays.equals(device.spki(), keys.ensureDeviceKey().spki()), "Device SPKI changed across ensure");
        status("A5_DEVICE level=" + device.securityLevel() + " strongbox_feature="
            + context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE));

        byte[] signature = keys.signDeviceResult(PAYLOAD);
        var verifier = new LocalKeyRegistration();
        verifier.register(VERSION, DEVICE_RESULT, device.spki());
        verifier.register(VERSION, DEVICE_RESULT, device.spki());
        require(verifier.verify(VERSION, DEVICE_RESULT, PAYLOAD, signature), "Device signature");
        require(!verifier.verify(VERSION, DEVICE_RESULT, changed(PAYLOAD), signature), "Changed payload accepted");
        require(!verifier.verify(VERSION, RULES, PAYLOAD, signature), "Unregistered rules purpose accepted");
        require(!verifier.verify(2, DEVICE_RESULT, PAYLOAD, signature), "Wrong version accepted");
        require(!verifier.verify(VERSION, DEVICE_RESULT, PAYLOAD, Arrays.copyOf(signature, signature.length + 1)),
            "Trailing DER accepted");
        require(!verifier.verify(VERSION, DEVICE_RESULT, PAYLOAD, new byte[]{0x30, 6, 2, 1, 0, 2, 1, 1}),
            "Zero DER scalar accepted");
        expectInvalid(() -> verifier.register(VERSION, RULES, new byte[]{0x30, 0}), "Malformed SPKI");
        expectInvalid(() -> verifier.register(VERSION, RULES, device.spki()), "Key reuse across purposes");
        status("A5_VECTOR purpose=device spki=" + base64(device.spki()) + " payload=" + base64(PAYLOAD)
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
                    if (store.getKey(RULES_ALIAS, null) instanceof PrivateKey rulesKey) {
                        requireUnauthenticatedRefusal(rulesKey, "after_lock_clear");
                    } else {
                        status("A5_RULES_ALIAS_UNAVAILABLE after_lock_clear");
                    }
                    require(runPrompt(keys, false) == null, "Rules prompted or signed after lock clear");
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
                requireUnauthenticatedRefusal(rulesKey, "without_prompt");
                verifier.register(VERSION, RULES, rules.spki());
                require(!verifier.verify(VERSION, RULES, PAYLOAD, signature), "Device signature accepted as rules");
                var wrongKey = new LocalKeyRegistration();
                wrongKey.register(VERSION, DEVICE_RESULT, rules.spki());
                require(!wrongKey.verify(VERSION, DEVICE_RESULT, PAYLOAD, signature), "Wrong registration accepted");
                expectInvalid(() -> verifier.register(VERSION, DEVICE_RESULT, rules.spki()), "Registration replacement");
                // A signature under the same public key also has to match its encoded purpose.
                var otherPurpose = new LocalKeyRegistration();
                otherPurpose.register(VERSION, RULES, device.spki());
                require(!otherPurpose.verify(VERSION, RULES, PAYLOAD, signature), "Purpose was not authenticated");
                if ("secured".equals(mode)) {
                    require(runPrompt(keys, true) == null, "Cancelled authentication signed");
                    status("A5_RULES_REFUSED cancelled");
                } else {
                    byte[] rulesSignature = runPrompt(keys, false);
                    require(rulesSignature != null, "System prompt did not return a signature");
                    require(verifier.verify(VERSION, RULES, PAYLOAD, rulesSignature), "Rules signature did not verify");
                    require(!verifier.verify(VERSION, RULES, changed(PAYLOAD), rulesSignature), "Changed rules accepted");
                    var sameKeyOtherPurpose = new LocalKeyRegistration();
                    sameKeyOtherPurpose.register(VERSION, DEVICE_RESULT, rules.spki());
                    require(!sameKeyOtherPurpose.verify(VERSION, DEVICE_RESULT, PAYLOAD, rulesSignature),
                        "Rules signature accepted for other purpose under the same key");
                    status("A5_VECTOR purpose=rules spki=" + base64(rules.spki()) + " payload=" + base64(PAYLOAD)
                        + " signature=" + base64(rulesSignature));
                    requireUnauthenticatedRefusal(rulesKey, "after_success_new_operation");
                }
            }
            default -> throw new AssertionError("Unknown fixture mode");
        }
        status("A5_VERIFIER altered_payload wrong_key wrong_purpose wrong_version malformed_der malformed_spki");
    }

    private byte[] runPrompt(AndroidDeviceKeys keys, boolean cancel) throws InterruptedException {
        var intent = new Intent(getTargetContext(), KeyFixtureActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        var activity = startActivitySync(intent);
        var cancellation = new CancellationSignal();
        var result = new AtomicReference<byte[]>();
        var callbacks = new AtomicInteger();
        var cancelledAtRefusal = new AtomicBoolean();
        var completed = new CountDownLatch(1);
        try {
            runOnMainSync(() -> {
                keys.authenticateAndSignRules(activity, PAYLOAD, cancellation, new AndroidDeviceKeys.RulesResult() {
                    @Override
                    public void signed(byte[] signature) {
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

    private void requireUnauthenticatedRefusal(PrivateKey key, String scenario) throws Exception {
        try {
            var signer = Signature.getInstance(LocalKeyRegistration.SIGNATURE);
            signer.initSign(key);
            signer.update(LocalKeyRegistration.message(RULES, PAYLOAD));
            signer.sign();
        } catch (GeneralSecurityException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                String type = cause.getClass().getSimpleName();
                if ("UserNotAuthenticatedException".equals(type) || "KeyPermanentlyInvalidatedException".equals(type)
                        || (cause instanceof android.security.KeyStoreException ks
                            && ks.getNumericErrorCode() == android.security.KeyStoreException.ERROR_USER_AUTHENTICATION_REQUIRED)) {
                    status("A5_KEYSTORE_REFUSED " + scenario + " " + type);
                    return;
                }
            }
            throw e;
        }
        throw new AssertionError("Keystore permitted unprompted rules signing: " + scenario);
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
