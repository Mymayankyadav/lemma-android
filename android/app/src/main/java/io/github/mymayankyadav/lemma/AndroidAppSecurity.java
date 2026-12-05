package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.view.Window;
import android.view.WindowManager;
import androidx.annotation.MainThread;
import androidx.annotation.RequiresApi;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.json.JSONObject;

/** Native screen protection and app-lock confirmation shared by the Capacitor plugins. */
public final class AndroidAppSecurity {
    private static final String SETTINGS = "lemma.app.security";
    private static final String SECURE_WINDOW = "secureWindow";
    private static final Map<Activity, AppLockConfirmation> pending = new IdentityHashMap<>();

    private AndroidAppSecurity() {}

    static Boolean readSecureWindowRequest(JSONObject arguments) {
        if (arguments == null || arguments.length() != 1) return null;
        return arguments.opt("enabled") instanceof Boolean enabled ? enabled : null;
    }

    static boolean isAppLockRequest(JSONObject arguments) {
        return arguments != null && arguments.length() == 0;
    }

    public static void setSecureWindow(Activity activity, boolean enabled, Consumer<Boolean> completion) {
        runOnUiThread(activity, completion, reply -> reply.accept(updateSecureWindow(activity, enabled)));
    }

    /** Apply the stored setting before the WebView is created and again when the activity starts. */
    @MainThread
    public static void restoreSecureWindow(Activity activity) {
        if (!featureEnabled(activity)) return;
        boolean enabled;
        try {
            enabled = settings(activity).getBoolean(SECURE_WINDOW, false);
        } catch (RuntimeException unavailable) {
            enabled = true;
        }
        applySecureWindow(activity.getWindow(), enabled);
    }

    public static void confirmAppLock(Activity activity, Consumer<Boolean> completion) {
        runOnUiThread(activity, completion, reply -> {
            if (pending.containsKey(activity)) {
                reply.accept(false);
                return;
            }
            AppLockConfirmation request = new AppLockConfirmation(new AndroidDevice(activity), authenticated -> {
                pending.remove(activity);
                reply.accept(authenticated);
            });
            pending.put(activity, request);
            request.start();
        });
    }

    @MainThread
    public static void cancelAppLock(Activity activity) {
        AppLockConfirmation request = pending.get(activity);
        if (request != null) request.cancel();
    }

    public static boolean featureEnabled(Activity activity) {
        return activity.getResources().getBoolean(R.bool.lemma_life_enabled);
    }

    private static boolean isActive(Activity activity) {
        return !activity.isFinishing() && !activity.isDestroyed() && featureEnabled(activity);
    }

    private static SharedPreferences settings(Activity activity) {
        return activity.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE);
    }

    private static boolean updateSecureWindow(Activity activity, boolean enabled) {
        Window window = activity.getWindow();
        if (window == null) return false;
        SharedPreferences settings = settings(activity);
        boolean previous = settings.getBoolean(SECURE_WINDOW, false);
        boolean applied = false;
        try {
            if (!settings.edit().putBoolean(SECURE_WINDOW, enabled).commit()) return false;
            applySecureWindow(window, enabled);
            applied = true;
            return true;
        } finally {
            if (!applied) settings.edit().putBoolean(SECURE_WINDOW, previous).apply();
        }
    }

    private static void applySecureWindow(Window window, boolean enabled) {
        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private static void runOnUiThread(Activity activity, Consumer<Boolean> completion,
            Consumer<Consumer<Boolean>> operation) {
        AtomicBoolean replied = new AtomicBoolean();
        Consumer<Boolean> reply = value -> {
            if (replied.compareAndSet(false, true)) completion.accept(value);
        };
        if (activity == null) {
            reply.accept(false);
            return;
        }
        try {
            activity.runOnUiThread(() -> {
                try {
                    if (isActive(activity)) operation.accept(reply);
                    else reply.accept(false);
                } catch (RuntimeException unavailable) {
                    reply.accept(false);
                }
            });
        } catch (RuntimeException unavailable) {
            reply.accept(false);
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    static BiometricPrompt.AuthenticationCallback authenticationCallback(Consumer<Boolean> result) {
        return new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult authentication) {
                result.accept(authentication != null);
            }

            @Override
            public void onAuthenticationError(int errorCode, CharSequence message) {
                result.accept(false);
            }

            @Override
            public void onAuthenticationFailed() {
                // The prompt remains available for retry or the device credential.
            }
        };
    }

    private static final class AndroidDevice implements AppLockConfirmation.Device {
        private final Activity activity;
        private final CancellationSignal cancellation = new CancellationSignal();

        AndroidDevice(Activity activity) {
            this.activity = activity;
        }

        @Override
        public int apiLevel() {
            return Build.VERSION.SDK_INT;
        }

        @Override
        public boolean isActive() {
            return AndroidAppSecurity.isActive(activity);
        }

        @Override
        public boolean hasSecureScreenLock() {
            KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
            return keyguard != null && keyguard.isDeviceSecure();
        }

        @Override
        public void authenticate(Consumer<Boolean> result) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                result.accept(false);
                return;
            }
            BiometricPrompt prompt = new BiometricPrompt.Builder(activity)
                .setTitle("Confirm app lock")
                .setDescription("Use your screen lock to continue in Lemma.")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                    | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build();
            prompt.authenticate(cancellation, activity.getMainExecutor(), authenticationCallback(result));
        }

        @Override
        public void cancelPrompt() {
            cancellation.cancel();
        }
    }
}
