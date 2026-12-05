package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.hardware.biometrics.BiometricPrompt;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class AppSecurityTest {
    @Test public void secureWindowRequiresExactlyOneBoolean() throws Exception {
        assertEquals(Boolean.TRUE, AndroidAppSecurity.readSecureWindowRequest(new JSONObject().put("enabled", true)));
        assertEquals(Boolean.FALSE, AndroidAppSecurity.readSecureWindowRequest(new JSONObject().put("enabled", false)));
        assertNull(AndroidAppSecurity.readSecureWindowRequest(null));
        assertNull(AndroidAppSecurity.readSecureWindowRequest(new JSONObject()));
        assertNull(AndroidAppSecurity.readSecureWindowRequest(new JSONObject().put("other", true)));
        assertNull(AndroidAppSecurity.readSecureWindowRequest(new JSONObject().put("enabled", true).put("other", false)));
        for (Object invalid : List.of(JSONObject.NULL, "true", "false", 1, new JSONArray(), new JSONObject())) {
            assertNull(AndroidAppSecurity.readSecureWindowRequest(new JSONObject().put("enabled", invalid)));
        }
    }

    @Test public void appLockRequiresAnEmptyRequest() throws Exception {
        assertTrue(AndroidAppSecurity.isAppLockRequest(new JSONObject()));
        assertFalse(AndroidAppSecurity.isAppLockRequest(null));
        assertFalse(AndroidAppSecurity.isAppLockRequest(new JSONObject().put("authenticated", true)));
    }

    @Test public void missingActivityRefusesBothOperations() {
        List<Boolean> results = new ArrayList<>();
        AndroidAppSecurity.setSecureWindow(null, true, results::add);
        AndroidAppSecurity.confirmAppLock(null, results::add);
        assertEquals(List.of(false, false), results);
    }

    @Test public void olderApiInactiveActivityAndInsecureOrMissingKeyguardSkipThePrompt() {
        Device old = new Device();
        old.apiLevel = 29;
        Device inactive = new Device();
        inactive.active = false;
        Device insecure = new Device();
        insecure.secure = false;
        for (Device device : List.of(old, inactive, insecure)) {
            List<Boolean> results = new ArrayList<>();
            new AppLockConfirmation(device, results::add).start();
            assertEquals(List.of(false), results);
            assertNull(device.promptResult);
        }
        assertEquals(0, old.lockChecks);
        assertEquals(0, inactive.lockChecks);
        assertEquals(1, insecure.lockChecks);
    }

    @Test public void keyguardAndPromptExceptionsRefuseWithoutLeavingAnActivePrompt() {
        Device keyguardFailure = new Device();
        keyguardFailure.keyguardCheck = () -> { throw new SecurityException("unavailable keyguard"); };
        Device promptFailure = new Device();
        promptFailure.showPrompt = () -> { throw new IllegalStateException("prompt unavailable"); };
        for (Device device : List.of(keyguardFailure, promptFailure)) {
            List<Boolean> results = new ArrayList<>();
            new AppLockConfirmation(device, results::add).start();
            if (device.promptResult != null) device.promptResult.accept(true);
            assertEquals(List.of(false), results);
            assertEquals(1, device.cancelled);
        }
        assertNull(keyguardFailure.promptResult);
    }

    @Test public void systemCancellationAndErrorsAreTerminalWhileFailedScansLeaveThePromptPending() {
        for (int error : new int[] {
                BiometricPrompt.BIOMETRIC_ERROR_CANCELED, BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
                BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL, BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
                BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT, BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT }) {
            Device device = new Device();
            List<Boolean> results = new ArrayList<>();
            new AppLockConfirmation(device, results::add).start();
            var callback = AndroidAppSecurity.authenticationCallback(device.promptResult);
            callback.onAuthenticationFailed();
            assertTrue(results.isEmpty());
            callback.onAuthenticationError(error, "test error");
            device.promptResult.accept(true);
            callback.onAuthenticationError(error, "duplicate error");
            assertEquals(List.of(false), results);
        }
    }

    @Test public void aMissingPlatformAuthenticationResultCannotAuthenticate() {
        List<Boolean> results = new ArrayList<>();
        AndroidAppSecurity.authenticationCallback(results::add).onAuthenticationSucceeded(null);
        assertEquals(List.of(false), results);
    }

    @Test public void aSingleSuccessfulPromptRequiresACurrentActivityAndScreenLock() {
        Device active = new Device();
        Device closedActivity = new Device();
        Device lockRemoved = new Device();
        Device confirmationCheckFailed = new Device();
        for (Device device : List.of(active, closedActivity, lockRemoved, confirmationCheckFailed)) {
            List<Boolean> results = new ArrayList<>();
            var request = new AppLockConfirmation(device, results::add);
            request.start();
            if (device == closedActivity) device.active = false;
            if (device == lockRemoved) device.secure = false;
            if (device == confirmationCheckFailed) device.keyguardCheck = () -> { throw new SecurityException("lock changed"); };
            device.promptResult.accept(true);
            device.promptResult.accept(false);
            request.cancel();
            assertEquals(List.of(device == active), results);
        }
    }

    @Test public void teardownRefusesEvenIfPlatformCancellationCallsBackAndThrows() {
        Device device = new Device();
        List<Boolean> results = new ArrayList<>();
        var request = new AppLockConfirmation(device, results::add);
        request.start();
        device.cancelPrompt = () -> {
            device.promptResult.accept(true);
            throw new IllegalStateException("cancelling prompt");
        };
        request.cancel();
        device.promptResult.accept(true);
        request.cancel();
        assertEquals(List.of(false), results);
        assertEquals(1, device.cancelled);
    }

    @Test public void teardownDuringKeyguardCheckSkipsThePrompt() {
        Device device = new Device();
        List<Boolean> results = new ArrayList<>();
        var request = new AppLockConfirmation(device, results::add);
        device.keyguardCheck = request::cancel;
        request.start();
        assertEquals(List.of(false), results);
        assertNull(device.promptResult);
        assertEquals(1, device.cancelled);
    }

    private static final class Device implements AppLockConfirmation.Device {
        int apiLevel = 30;
        boolean active = true;
        boolean secure = true;
        int lockChecks;
        int cancelled;
        Consumer<Boolean> promptResult;
        Runnable keyguardCheck = () -> {};
        Runnable showPrompt = () -> {};
        Runnable cancelPrompt = () -> {};

        @Override public int apiLevel() { return apiLevel; }
        @Override public boolean isActive() { return active; }
        @Override public boolean hasSecureScreenLock() {
            lockChecks++;
            keyguardCheck.run();
            return secure;
        }
        @Override public void authenticate(Consumer<Boolean> result) {
            promptResult = result;
            showPrompt.run();
        }
        @Override public void cancelPrompt() {
            cancelled++;
            cancelPrompt.run();
        }
    }
}
