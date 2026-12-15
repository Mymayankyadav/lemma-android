package io.github.mymayankyadav.lemma.browser.siteaccess;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.RadioButton;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import kotlin.Unit;
import kotlin.jvm.internal.DefaultConstructorMarker;
import org.lemma.browser.agent.AndroidDriveScheduler;
import org.lemma.browser.agent.DriveGeckoView;
import org.lemma.browser.agent.DriveLifecycle;
import org.lemma.browser.agent.ElementRef;
import org.lemma.browser.agent.PauseReason;
import org.lemma.browser.agent.approval.ApprovalAuthority;
import org.lemma.browser.agent.approval.ApprovalDetails;
import org.lemma.browser.agent.approval.ApprovalRequestCommitment;
import org.lemma.browser.agent.approval.ApprovalSignature;
import org.lemma.browser.agent.approval.ApprovalSummary;
import org.lemma.browser.agent.approval.P256ApprovalVerifier;
import org.lemma.browser.agent.approval.PasskeyChoice;
import org.lemma.browser.agent.approval.PasskeyPrompt;
import org.lemma.browser.approvals.LemmaTokens;
import org.lemma.browser.rules.ActionClass;
import org.lemma.browser.rules.Preset;
import org.lemma.browser.rules.RuleDefaults;
import org.lemma.browser.rules.RuleEngine;
import org.lemma.browser.rules.RuleRequest;

import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalSheet.Outcome;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalSheet.Refusal;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalSheet.Selection;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalSigner;
import io.github.mymayankyadav.lemma.gateway.keys.BrowserFillApprovalPrompt;

/** Runs the real sheet in the disposable browser test APK with a controllable passkey result. */
public final class SiteAccessApprovalInstrumentation extends Instrumentation {
    private static final String ORIGIN = "https://catalogue.fixture.invalid:8443";
    private static final String REASON = "Compare the public catalogue prices for the current task.";

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        start();
    }

    @Override public void onStart() {
        var result = new Bundle();
        var test = new Bundle();
        test.putString("id", "A20SiteAccess");
        test.putString("class", getClass().getName());
        test.putString("test", "siteAccessApprovalInBothThemes");
        test.putInt("numtests", 1);
        test.putInt("current", 1);
        sendStatus(1, test);
        int exit = Activity.RESULT_CANCELED;
        FixtureActivity activity = null;
        try {
            activity = (FixtureActivity) startActivitySync(new Intent(getTargetContext(), FixtureActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            if (Build.VERSION.SDK_INT < 30) unsupportedFillRefusesBeforeKeyPreparation(activity);
            verifyTheme(activity, false);
            verifyTheme(activity, true);
            passkeyWindowFocusKeepsTheKitSession(activity);
            panePausesWhenPromptOwnershipEnds(activity);
            io.github.mymayankyadav.lemma.browser.session.SiteAccessBindingInstrumentation.run(this, activity);
            detachingCancelsSigning(activity);
            SiteAccessAuditInstrumentationChecks.run(getTargetContext());
            SiteAccessStoreInstrumentationChecks.run(getTargetContext());
            result.putString(REPORT_KEY_STREAMRESULT, "A20_SITE_ACCESS_PASS approval, decline, focus, detach, TalkBack, Keystore and SQLite\n"
                    + "Screenshots in files/a20-site-access-warm-paper.png and files/a20-site-access-warm-graphite.png\n");
            sendStatus(0, test);
            exit = Activity.RESULT_OK;
        } catch (Exception | AssertionError failure) {
            String stack = Log.getStackTraceString(failure);
            result.putString(REPORT_KEY_STREAMRESULT, "A20_SITE_ACCESS_FAIL " + stack);
            test.putString("stack", stack);
            sendStatus(-2, test);
        } finally {
            if (activity != null) runOnMainSync(activity::finish);
            finish(exit, result);
        }
    }

    private void unsupportedFillRefusesBeforeKeyPreparation(FixtureActivity activity) {
        onUi(() -> {
            // There is no enrollment on this device. Refusal must precede any attempt to use one.
            var result = BrowserFillApprovalPrompt.sign(activity, null,
                    work -> { throw new AssertionError("Scheduled key preparation below API 30"); },
                    new byte[] { 1 }, System.currentTimeMillis() + 30_000, "Approve", ORIGIN,
                    () -> true, showing -> { throw new AssertionError("Opened a prompt below API 30"); });
            check(result.getNow(null) == ApprovalSigner.Refusal.DECLINED,
                    "Unsupported Android version did not decline fill immediately");
        });
    }

    private void verifyTheme(FixtureActivity activity, boolean dark) throws Exception {
        var prompt = open(activity, dark);
        awaitUi(() -> button(activity.host, "Approve with passkey").isEnabled(), "The tap guard did not release");
        var screenshot = new AtomicReference<Bitmap>();
        onUi(() -> {
            verifyTalkBack(activity);
            screenshot.set(screenshot(activity.host));
            if (dark) {
                button(activity.host, "Don't").performClick();
            } else {
                radio(activity.host, "Everyday").performClick();
                radio(activity.host, "Until I revoke").performClick();
                button(activity.host, "Approve with passkey").performClick();
                check(!prompt.result().isDone() && activity.sheet.isAuthenticating(), "The sheet completed before authentication");
                check(prompt.passkey().calls == 1 && new Selection("everyday", "until-revoked").equals(prompt.passkey().selection),
                        "The guarded tap did not sign the selected options");
                check(!radio(activity.host, "Read only").isEnabled() && !radio(activity.host, "This session only").isEnabled(),
                        "The signed options can change during authentication");
                prompt.passkey().nativeRequest.complete("fixture signed grant");
            }
        });
        writeScreenshot(screenshot.get(), dark);
        Outcome<String> outcome = prompt.result().get(5, TimeUnit.SECONDS);
        if (dark) {
            check(outcome.refusal() == Refusal.DECLINED && outcome.approval() == null && prompt.passkey().calls == 0,
                    "Don't invoked the passkey or granted access");
        } else {
            check(outcome.refusal() == null && "fixture signed grant".equals(outcome.approval())
                            && new Selection("everyday", "until-revoked").equals(outcome.selection()),
                    "The current native signature and exact choices did not reach the host");
        }
        onUi(() -> check(activity.host.getChildCount() == 1
                && activity.page.getImportantForAccessibility() == View.IMPORTANT_FOR_ACCESSIBILITY_YES,
                "The completed overlay still obscures TalkBack's browser controls"));
    }

    private void detachingCancelsSigning(FixtureActivity activity) throws Exception {
        var prompt = open(activity, false);
        awaitUi(() -> button(activity.host, "Approve with passkey").isEnabled(), "The lifecycle fixture did not draw");
        onUi(() -> {
            button(activity.host, "Approve with passkey").performClick();
            check(prompt.passkey().calls == 1 && !prompt.passkey().nativeRequest.isDone(), "No native approval is pending");
            activity.setContentView(new FrameLayout(activity));
        });
        check(prompt.result().get(5, TimeUnit.SECONDS).refusal() == Refusal.DECLINED
                && prompt.passkey().nativeRequest.isCancelled(), "Detaching left an approval running");
    }

    private void passkeyWindowFocusKeepsTheKitSession(FixtureActivity activity) throws Exception {
        onUi(() -> activity.mount(false));
        awaitUi(() -> activity.resumed && activity.host.hasWindowFocus(), "The lifecycle fixture did not gain focus");
        var created = new AtomicReference<FocusFixture>();
        onUi(() -> {
            var gecko = new DriveGeckoView(activity);
            activity.host.addView(gecko, new FrameLayout.LayoutParams(1, 1));
            var pauses = new ArrayList<PauseReason>();
            var prompt = new AtomicReference<PasskeyPrompt>();
            var lifecycle = new DriveLifecycle(activity, gecko, prompt::get, () -> Unit.INSTANCE, reason -> {
                pauses.add(reason);
                return Unit.INSTANCE;
            });
            var dialog = new Dialog(activity);
            var label = new TextView(activity);
            label.setText("Passkey window fixture");
            dialog.setContentView(label);
            created.set(new FocusFixture(gecko, lifecycle, dialog, prompt, pauses));
        });
        var fixture = created.get();
        try {
            awaitUi(fixture.lifecycle()::isAvailable, "The focused Gecko view was not available");
            var approval = new AtomicReference<CompletableFuture<Outcome<String>>>();
            var passkey = new FakePasskey();
            onUi(() -> {
                fixture.presentPrompt();
                approval.set(activity.sheet.show(ORIGIN, REASON,
                        () -> activity.resumed && activity.host.hasWindowFocus(), passkey));
            });
            awaitUi(() -> button(activity.host, "Approve with passkey").isEnabled() && fixture.canLaunch(),
                    "The focus fixture could not approve");
            onUi(() -> {
                button(activity.host, "Approve with passkey").performClick();
                check(activity.sheet.isAuthenticating() && passkey.calls == 1, "Expected a pending passkey");
                fixture.launchPrompt();
                fixture.dialog().show();
            });
            awaitUi(() -> fixture.dialog().isShowing() && !fixture.gecko().hasWindowFocus(), "The passkey fixture did not take window focus");
            onUi(() -> {
                check(!fixture.lifecycle().isAvailable() && fixture.pauses().isEmpty(),
                        "The unfocused Kit must refuse actions without pausing for the passkey window");
                passkey.nativeRequest.complete("fixture signature after window focus loss");
            });
            waitForIdleSync();
            onUi(() -> {
                check(!approval.get().isDone(), "The signature escaped while the browser lacked focus");
                fixture.dialog().dismiss();
            });
            check(approval.get().get(5, TimeUnit.SECONDS).approval() != null, "The signature was lost when focus returned");
            awaitUi(fixture.lifecycle()::isAvailable, "The Kit did not become available when focus returned");
            onUi(() -> {
                check(fixture.pauses().isEmpty(), "The Kit unexpectedly paused after the completed passkey");
                fixture.retirePrompt();
                fixture.presentPrompt();
                activity.sheet.show(ORIGIN, REASON, () -> activity.resumed && activity.host.hasWindowFocus(), new FakePasskey());
            });
            awaitUi(() -> button(activity.host, "Approve with passkey").isEnabled(), "The pre-launch fixture could not approve");
            onUi(() -> {
                button(activity.host, "Approve with passkey").performClick();
                check(activity.sheet.isAuthenticating() && !fixture.prompt().get().getSigning(),
                        "Expected a signing operation before prompt launch");
                fixture.dialog().show();
            });
            awaitUi(() -> !fixture.gecko().hasWindowFocus() && fixture.pauses().contains(PauseReason.LEFT),
                    "Ordinary focus loss during signing preparation did not pause the Kit");
            onUi(() -> fixture.dialog().dismiss());
            awaitUi(() -> fixture.lifecycle().isAvailable() && fixture.canLaunch(), "The Gecko view did not regain focus");
            onUi(() -> {
                check(activity.sheet.isAuthenticating(), "The detach fixture lacks a pending passkey");
                fixture.launchPrompt();
                fixture.pauses().clear();
                activity.host.removeView(fixture.gecko());
            });
            // DriveLifecycle posts the detach pause after the view traversal.
            waitForIdleSync();
            onUi(() -> {
                check(!fixture.lifecycle().isAvailable(), "Detached Gecko stayed available");
                check(fixture.pauses().equals(List.of(PauseReason.LEFT)), "Detaching Gecko during a passkey must pause");
                fixture.lifecycle().onActivityPaused(activity);
                check(!fixture.lifecycle().isAvailable(), "The paused Activity kept the Kit available");
                check(fixture.pauses().equals(List.of(PauseReason.LEFT, PauseReason.LEFT)), "Activity pause must still revoke availability");
                activity.sheet.dismiss();
            });
        } finally {
            onUi(() -> {
                fixture.dialog().dismiss();
                fixture.retirePrompt();
                fixture.lifecycle().close();
            });
        }
    }

    private void panePausesWhenPromptOwnershipEnds(FixtureActivity activity) {
        var gateway = new PaneFocusGateway();
        var created = new AtomicReference<BrowserSessionPane>();
        var window = new AtomicReference<Dialog>();
        onUi(() -> {
            activity.mount(false);
            var pane = new BrowserSessionPane(activity, gateway, gateway, () -> true);
            activity.host.addView(pane, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
            pane.setResumed(activity.resumed);
            pane.setTopResumed(true);
            created.set(pane);
            var dialog = new Dialog(activity);
            var text = new TextView(activity);
            text.setText("Native approval fixture");
            dialog.setContentView(text);
            window.set(dialog);
        });
        var pane = created.get();
        var dialog = window.get();
        try {
            awaitUi(pane::visibleAndUnlocked, "The pane fixture never gained browser focus");
            onUi(() -> {
                pane.request(new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Fixture chat",
                        CommandGateway.Mode.DRIVE, "chat_start", null, List.of(), REASON, 15, Instant.now().plusSeconds(60)));
                button(pane, "Start").performClick();
            });
            awaitUi(() -> findLabel(pane, "Claude is driving") != null, "The pane fixture never started Drive");
            onUi(() -> {
                gateway.ownsPrompt = true;
                dialog.show();
            });
            awaitUi(() -> !pane.hasWindowFocus() && gateway.focusChecks >= 2, "The pane did not wait for its native prompt");
            onUi(() -> {
                check(gateway.paused == null && gateway.kitPauses == 0, "The pane paused while the native prompt owned focus");
                gateway.ownsPrompt = false;
            });
            awaitUi(() -> dialog.isShowing() && !pane.hasWindowFocus() && gateway.paused == BrowserSessionHost.Pause.BACKGROUND,
                    "The pane did not pause when prompt ownership ended while blurred");
            onUi(() -> {
                check(gateway.leasePauses == 1 && gateway.kitPauses == 1, "The pane left the lease or Kit running");
                dialog.dismiss();
            });
            awaitUi(pane::visibleAndUnlocked, "Focus never returned to the paused pane");
            onUi(() -> check(findLabel(pane, "Give back to Claude") != null && findLabel(pane, "You are driving") != null,
                    "The pane resumed Drive without a Give back tap"));
        } finally {
            onUi(() -> {
                dialog.dismiss();
                pane.close();
            });
        }
    }

    private Presented open(FixtureActivity activity, boolean dark) {
        onUi(() -> activity.mount(dark));
        try {
            awaitUi(() -> activity.resumed && activity.host.isAttachedToWindow() && activity.host.hasWindowFocus()
                    && activity.hasWindowFocus() && !activity.isFinishing() && !activity.isDestroyed(),
                    "The fixture could not take browser focus");
        } catch (AssertionError timeout) {
            // Identify a locked or dormant emulator separately from a detached or replaced Activity.
            var state = new AtomicReference<String>();
            onUi(() -> state.set("resumed=" + activity.resumed + ", attached=" + activity.host.isAttachedToWindow()
                    + ", windowFocus=" + activity.hasWindowFocus() + ", destroyed=" + activity.isDestroyed()
                    + ", interactive=" + activity.getSystemService(PowerManager.class).isInteractive()
                    + ", keyguard=" + activity.getSystemService(KeyguardManager.class).isKeyguardLocked()));
            throw new AssertionError(timeout.getMessage() + " (" + state.get() + ")", timeout);
        }
        var presented = new AtomicReference<Presented>();
        onUi(() -> {
            var passkey = new FakePasskey();
            var result = activity.sheet.show(ORIGIN, REASON,
                    () -> activity.resumed && !activity.isFinishing() && activity.host.hasWindowFocus(), passkey);
            Button approve = button(activity.host, "Approve with passkey");
            Button decline = button(activity.host, "Don't");
            check(!approve.isEnabled() && !decline.isEnabled(), "A newly mounted sheet accepted an immediate tap");
            approve.performClick();
            decline.performClick();
            check(passkey.calls == 0 && !result.isDone(), "A tap before the first visible draw changed the response");
            presented.set(new Presented(result, passkey));
        });
        return presented.get();
    }

    private static void verifyTalkBack(FixtureActivity activity) {
        View overlay = activity.host.getChildAt(1);
        if (Build.VERSION.SDK_INT >= 28) {
            check("Site access request".contentEquals(overlay.getAccessibilityPaneTitle()), "Missing TalkBack pane title");
        }
        TextView exact = label(overlay, ORIGIN);
        check(exact.getTextSize() > label(overlay, REASON).getTextSize(), "Origin is no larger than the reason");
        check(("Requested origin, " + ORIGIN).contentEquals(exact.createAccessibilityNodeInfo().getContentDescription()),
                "TalkBack does not announce the full origin");
        check(REASON.contentEquals(label(overlay, REASON).createAccessibilityNodeInfo().getText()), "The reason is inaccessible");
        verifyRadio(overlay, "Read only", "Access, Read only", true);
        verifyRadio(overlay, "Everyday", "Access, Everyday", false);
        verifyRadio(overlay, "This session only", "How long, This session only", true);
        verifyRadio(overlay, "Until I revoke", "How long, Until I revoke", false);
        verifyAction(overlay, "Approve with passkey", "Approve with passkey for " + ORIGIN);
        verifyAction(overlay, "Don't", "Don't allow access to " + ORIGIN);
        check(activity.page.getImportantForAccessibility() == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                "TalkBack can reach the page behind the sheet");
    }

    private static void verifyRadio(View overlay, String label, String spoken, boolean checked) {
        var info = radio(overlay, label).createAccessibilityNodeInfo();
        check(info.isCheckable() && info.isChecked() == checked && spoken.contentEquals(info.getContentDescription()),
                "Incorrect TalkBack role, label or default for " + label);
    }

    private static void verifyAction(View overlay, String label, String spoken) {
        Button button = button(overlay, label);
        var info = button.createAccessibilityNodeInfo();
        int minHeight = Math.round(48 * button.getResources().getDisplayMetrics().density);
        check(info.isEnabled() && info.isClickable() && spoken.contentEquals(info.getContentDescription())
                && button.getHeight() >= minHeight, "Incorrect TalkBack or touch target for " + label);
    }

    private static Bitmap screenshot(View host) {
        float density = host.getResources().getDisplayMetrics().density;
        int width = Math.round(390 * density);
        int height = Math.round(844 * density);
        host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        host.layout(0, 0, width, height);
        var bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        host.draw(new Canvas(bitmap));
        return bitmap;
    }

    private void writeScreenshot(Bitmap screenshot, boolean dark) throws IOException {
        var palette = dark ? LemmaTokens.INSTANCE.getWarmGraphite() : LemmaTokens.INSTANCE.getWarmPaper();
        var target = new File(getTargetContext().getFilesDir(),
                dark ? "a20-site-access-warm-graphite.png" : "a20-site-access-warm-paper.png");
        try (var output = new FileOutputStream(target)) {
            check(hasColor(screenshot, (int) palette.getSurfaceOverlay()), "The themed sheet background is missing");
            check(hasColor(screenshot, (int) palette.getActionBg()), "The themed approval action is missing");
            check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output), "Could not write the screenshot");
        } finally {
            screenshot.recycle();
        }
    }

    private static boolean hasColor(Bitmap screenshot, int color) {
        int matches = 0;
        int[] row = new int[screenshot.getWidth()];
        for (int y = 0; y < screenshot.getHeight(); y++) {
            screenshot.getPixels(row, 0, row.length, 0, y, row.length, 1);
            for (int pixel : row) {
                if (pixel == color && ++matches >= 12) return true;
            }
        }
        return false;
    }

    private void awaitUi(BooleanSupplier ready, String message) {
        var found = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            onUi(() -> found.set(ready.getAsBoolean()));
            if (found.get()) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(message);
    }

    private void onUi(Runnable work) {
        var failure = new AtomicReference<Throwable>();
        runOnMainSync(() -> {
            try {
                work.run();
            } catch (RuntimeException | AssertionError error) {
                failure.set(error);
            }
        });
        if (failure.get() instanceof RuntimeException error) throw error;
        if (failure.get() instanceof AssertionError error) throw error;
    }

    private static TextView label(View view, String label) {
        TextView text = findLabel(view, label);
        check(text != null, "The sheet is missing " + label);
        return text;
    }

    private static Button button(View view, String name) { return (Button) label(view, name); }

    private static RadioButton radio(View view, String name) { return (RadioButton) label(view, name); }

    private static TextView findLabel(View view, String label) {
        if (!view.isShown()) return null;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                TextView nested = findLabel(group.getChildAt(index), label);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record Presented(CompletableFuture<Outcome<String>> result, FakePasskey passkey) {}
    private record FocusFixture(DriveGeckoView gecko, DriveLifecycle lifecycle, Dialog dialog,
            AtomicReference<PasskeyPrompt> prompt, List<PauseReason> pauses) {
        void presentPrompt() {
            // Origin is a Kotlin value class. javac hides these public JVM constructors, whose
            // unboxed Origin is a String followed later by the Kotlin constructor marker.
            var origin = "https://general.fixture.invalid";
            var defaults = RuleDefaults.Companion.bundled();
            var details = new ApprovalDetails.Delete(List.of("Fixture draft"));
            ApprovalSummary summary;
            RuleRequest request;
            try {
                summary = ApprovalSummary.class.getConstructor(String.class, String.class, String.class,
                        String.class, ElementRef.class, ApprovalDetails.class, ApprovalRequestCommitment.class,
                        DefaultConstructorMarker.class).newInstance("fixture-session", "fixture-step", "t1",
                        origin, new ElementRef("123-456-789:1", "e1"), details, null, null);
                request = RuleRequest.class.getConstructor(String.class, String.class, String.class, String.class,
                        String.class, ActionClass.class, Preset.class, DefaultConstructorMarker.class)
                        .newInstance("fixture-owner", "fixture-phone", summary.getSessionId(), defaults.getRevision(),
                                origin, details.getAction(), Preset.STANDARD, null);
            } catch (ReflectiveOperationException incompatibleKit) {
                throw new AssertionError("The Kit approval constructors changed", incompatibleKit);
            }

            var clock = Clock.systemUTC();
            var rule = new RuleEngine(defaults, null, clock, true)
                    .evaluateStep(request, summary.bytes(), null, null, null, List.of(), Set.of(), false);
            // The Kit owns the native window while its signer is pending. Only the real Site Access
            // sheet below delivers a fixture signature. No Drive operation receives an approval.
            var authority = new ApprovalAuthority(frame -> new CompletableFuture<ApprovalSignature>(),
                    () -> null, P256ApprovalVerifier.INSTANCE, clock, SystemClock::elapsedRealtime);
            var offered = PasskeyPrompt.Companion.open(summary, rule.getPasskey(), authority,
                    new AndroidDriveScheduler(), lifecycle::isAvailable);
            check(offered != null && offered.markPresented(), "The Kit did not present a passkey approval");
            prompt.set(offered);
        }

        boolean canLaunch() {
            return prompt.get().canChoose(PasskeyChoice.APPROVE);
        }

        void launchPrompt() {
            var current = prompt.get();
            check(current.choose(PasskeyChoice.APPROVE) && current.getSigning(),
                    "The Kit did not enter the native signing window");
        }

        void retirePrompt() {
            var current = prompt.getAndSet(null);
            if (current != null) current.cancel();
        }
    }

    private static final class PaneFocusGateway implements BrowserSessionHost.Gateway, BrowserSessionHost.Kit {
        private boolean ownsPrompt;
        private int focusChecks;
        private BrowserSessionHost.Pause paused;
        private int leasePauses;
        private int kitPauses;

        @Override public CompletableFuture<BrowserSessionHost.Started> start(BrowserSessionHost.Setup setup) {
            var permit = new CommandGateway.Permit(setup.mode(), UUID.randomUUID(), setup.client(), UUID.randomUUID(),
                    1, Instant.now().plusSeconds(60));
            return CompletableFuture.completedFuture(new BrowserSessionHost.Started(permit, null));
        }

        @Override public CompletableFuture<BrowserSessionHost.Started> resume(BrowserSessionHost.Started prior) {
            throw new AssertionError("The fixture did not tap Give back");
        }

        @Override public CompletableFuture<UUID> approveAttach(UUID session, String reference, UUID request, UUID client) {
            throw new AssertionError("The fixture did not request Attach");
        }

        @Override public CommandGateway.Lease connect(CommandGateway.Permit permit, CommandGateway.Recipient kit) {
            return new CommandGateway.Lease() {
                @Override public void pause() { leasePauses++; }
                @Override public void close() {}
            };
        }

        @Override public void pause(UUID session, BrowserSessionHost.Pause reason) { paused = reason; }
        @Override public void stop() { throw new AssertionError("The fixture did not tap Stop"); }

        @Override public boolean siteAccessAuthenticating() {
            focusChecks++;
            return ownsPrompt;
        }

        @Override public CompletableFuture<CommandGateway.Outcome> execute(CommandGateway.Work work) {
            throw new AssertionError("The fixture did not dispatch a command");
        }

        @Override public void pause() { kitPauses++; }
    }

    private static final class FakePasskey implements SiteAccessApprovalSheet.Passkey<String> {
        private final CompletableFuture<String> nativeRequest = new CompletableFuture<>();
        private Selection selection;
        private int calls;

        @Override public CompletableFuture<String> sign(Selection choice) {
            calls++;
            selection = choice;
            return nativeRequest;
        }
    }

    public static final class FixtureActivity extends Activity {
        private FrameLayout host;
        private TextView page;
        private SiteAccessApprovalSheet sheet;
        private boolean resumed;

        @Override protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            // The device job wakes the display before Gradle builds the APK. By launch it can be asleep
            // again. Wake only this fixture's window and keep it awake across sheet and Gecko changes.
            if (Build.VERSION.SDK_INT >= 27) setTurnScreenOn(true);
            else getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            setContentView(new FrameLayout(this));
        }

        @Override protected void onResume() {
            super.onResume();
            resumed = true;
        }

        @Override protected void onPause() {
            resumed = false;
            if (sheet != null) sheet.dismiss();
            super.onPause();
        }

        private void mount(boolean dark) {
            var config = new Configuration(getResources().getConfiguration());
            config.uiMode = (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                    | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
            var theme = new ContextThemeWrapper(createConfigurationContext(config),
                    dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
            var palette = dark ? LemmaTokens.INSTANCE.getWarmGraphite() : LemmaTokens.INSTANCE.getWarmPaper();
            host = new FrameLayout(theme);
            page = new TextView(theme);
            page.setText("Fixture browser page");
            page.setTextColor((int) palette.getTextPrimary());
            page.setBackgroundColor((int) palette.getSurfacePage());
            page.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            host.addView(page, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            setContentView(host);
            sheet = new SiteAccessApprovalSheet(host);
        }
    }
}
