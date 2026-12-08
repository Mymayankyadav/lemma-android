package io.github.mymayankyadav.lemma.browser.securefill.fixture;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import io.github.mymayankyadav.lemma.browser.securefill.SmsCodeSource;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the production receiver and Activity with emulator telephony and Google Play services. */
public final class SmsConsentInstrumentation extends Instrumentation {
    private String mode;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        mode = arguments.getString("mode", "allow");
        start();
    }

    @Override public void onStart() {
        Bundle status = new Bundle();
        FixtureActivity owner = null;
        int result = Activity.RESULT_CANCELED;
        try {
            owner = (FixtureActivity) startActivitySync(new Intent(getTargetContext(), FixtureActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            verify(owner);
            status.putString("stream", "\nA19_SMS_CONSENT_PASS " + mode + "\n");
            result = Activity.RESULT_OK;
        } catch (Exception | AssertionError failure) {
            status.putString("stream", "\nA19_SMS_CONSENT_FAIL " + failure + "\n");
        } finally {
            if (owner != null) runOnMainSync(owner::finish);
            finish(result, status);
        }
    }

    private void verify(FixtureActivity owner) throws Exception {
        check(owner.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_DENIED
                        && owner.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_DENIED,
                "The fixture must start without SMS permissions");
        awaitOwnerFocus(owner);
        var finished = new CompletableFuture<Void>();
        var started = new AtomicReference<CompletableFuture<SmsCodeSource.Code>>();
        long start = System.currentTimeMillis();
        runOnMainSync(() -> started.set(owner.source.request(finished).toCompletableFuture()));
        var reply = started.get();
        try {
            var ready = new Bundle();
            ready.putString("stream", "\nA19_SMS_WAITING\n");
            sendStatus(Activity.RESULT_FIRST_USER, ready);
            var choice = awaitConsent(owner, reply);
            long consentShown = System.currentTimeMillis();
            check(!reply.isDone(), "SMS was released before the owner consent result");
            if (mode.equals("stop")) finished.complete(null);
            else check(choice.performAction(AccessibilityNodeInfo.ACTION_CLICK), "Consent action was not accepted");
            try (SmsCodeSource.Code code = reply.get(8, TimeUnit.SECONDS)) {
                if (mode.equals("allow")) {
                    check(code != null, "The granted SMS did not yield a code with sender metadata");
                    check("5551234567".equals(code.getSender()), "Originating address did not match the emulator sender");
                    check(code.getArrivedAtMillis() >= start && code.getArrivedAtMillis() <= consentShown,
                            "Timestamp was not captured before the owner responded");
                    char[] digits = code.takeDigits();
                    try {
                        check(Arrays.equals("048215".toCharArray(), digits), "Wrong digits extracted from the granted SMS");
                        check(code.takeDigits() == null, "The digits transferred twice");
                    } finally {
                        if (digits != null) Arrays.fill(digits, '\u0000');
                    }
                } else check(code == null, "Decline or Stop released a code");
            }
            awaitOwnerFocus(owner);
            var inactive = new AtomicBoolean();
            runOnMainSync(() -> inactive.set(!owner.source.trustedPromptHasFocus()));
            check(inactive.get(), "The retired consent prompt still owns focus");
        } finally {
            finished.complete(null);
        }
    }

    private AccessibilityNodeInfo awaitConsent(FixtureActivity owner, CompletableFuture<?> reply) {
        long deadline = SystemClock.uptimeMillis() + 25_000;
        do {
            check(!reply.isDone(), "Listening ended before the real consent prompt appeared");
            var trusted = new AtomicBoolean();
            runOnMainSync(() -> trusted.set(owner.source.trustedPromptHasFocus()));
            var root = getUiAutomation().getRootInActiveWindow();
            if (trusted.get() && root != null && "com.google.android.gms".equals(String.valueOf(root.getPackageName()))) {
                var choice = findChoice(root, !mode.equals("deny"));
                if (choice != null) return choice;
            }
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The Play services consent dialog did not appear on this emulator");
    }

    private static AccessibilityNodeInfo findChoice(AccessibilityNodeInfo node, boolean allow) {
        String id = node.getViewIdResourceName();
        String label = String.valueOf(node.getText());
        if (node.isClickable() && (allow
                ? "android:id/button1".equals(id) || "Allow".equalsIgnoreCase(label)
                : "android:id/button2".equals(id) || "Deny".equalsIgnoreCase(label)
                    || "Don't allow".equalsIgnoreCase(label) || "Don’t allow".equalsIgnoreCase(label))) return node;
        for (int index = 0; index < node.getChildCount(); index++) {
            var child = node.getChild(index);
            var choice = child == null ? null : findChoice(child, allow);
            if (choice != null) return choice;
        }
        return null;
    }

    private void awaitOwnerFocus(FixtureActivity owner) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            var focused = new AtomicBoolean();
            runOnMainSync(() -> focused.set(owner.hasWindowFocus()));
            if (focused.get()) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The fixture owner did not regain focus");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static final class FixtureActivity extends Activity {
        private SmsCodeSource source;

        @Override protected void onCreate(Bundle state) {
            super.onCreate(state);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            var title = new TextView(this);
            title.setText("Lemma SMS consent fixture");
            setContentView(title);
            source = new SmsCodeSource(this);
        }

        @Override protected void onDestroy() {
            source.close();
            super.onDestroy();
        }
    }
}
