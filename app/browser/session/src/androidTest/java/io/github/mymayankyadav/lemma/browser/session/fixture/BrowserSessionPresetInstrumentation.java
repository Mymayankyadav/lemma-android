package io.github.mymayankyadav.lemma.browser.session.fixture;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Attach;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Gateway;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Pause;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Started;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Lease;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Recipient;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs in a disposable, unlocked Android fixture app. */
public final class BrowserSessionPresetInstrumentation extends Instrumentation {
    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        start();
    }

    @Override public void onStart() {
        var result = new Bundle();
        int status = Activity.RESULT_CANCELED;
        FixtureActivity activity = null;
        try {
            activity = (FixtureActivity) startActivitySync(new Intent(getTargetContext(), FixtureActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            verifyChatStartWaitsForSelectedPage(activity);
            verifyOpenClaudeHandoff(activity);
            result.putString("stream", "A8_BROWSER_PRESET_PASS");
            status = Activity.RESULT_OK;
        } catch (RuntimeException | AssertionError failed) {
            result.putString("stream", failed.toString());
        } finally {
            if (activity != null) runOnMainSync(activity::finish);
            finish(status, result);
        }
    }

    private void verifyChatStartWaitsForSelectedPage(FixtureActivity activity) {
        var visible = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            runOnMainSync(() -> visible.set(activity.pane.visibleAndUnlocked()));
            if (!visible.get()) SystemClock.sleep(25);
        } while (!visible.get() && SystemClock.uptimeMillis() < deadline);
        check(visible.get(), "The fixture browser did not become focused and unlocked");

        var request = new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Fixture chat", Mode.DRIVE,
                "chat_start", null, List.of(), "Compare public catalogue prices", 15, Instant.now().plusSeconds(60));
        String editedTask = "Compare the public fixture catalogue";
        runOnMainSync(() -> {
            activity.nextStart = new Started(new Permit(Mode.DRIVE, UUID.randomUUID(), request.client(),
                    UUID.randomUUID(), 7, Instant.now().plusSeconds(850)), null);
            activity.pane.request(request);
            var task = findLabel(activity.pane, request.task());
            check(task instanceof android.widget.EditText, "The setup task field was not shown");
            ((android.widget.EditText) task).setText(editedTask);
            click(activity.pane, "Allow history search");
        });
        waitForIdleSync();
        runOnMainSync(() -> click(activity.pane, "Shopping"));
        waitForIdleSync();
        runOnMainSync(() -> {
            check(activity.pane.visibleAndUnlocked(), "Opening a preset withdrew browser focus");
            click(activity.pane, "Start");
            click(activity.pane, "Continue setup");
            check(activity.starts == 0 && findLabel(activity.pane, "Start") == null,
                    "The blank page started or dismissed the request");
            activity.pane.setResumed(false);
            activity.pane.ownerTookOver();
            activity.selectedPage = true;
            activity.pane.setResumed(true);
            click(activity.pane, "Continue setup");
            check(activity.starts == 0, "Selecting a page started the request without confirmation");
            click(activity.pane, "Start");
            var selected = activity.submitted;
            check(activity.starts == 1 && selected != null && selected.mode() == request.mode()
                            && request.id().equals(selected.request()) && request.client().equals(selected.client())
                            && selected.task().equals(editedTask) && selected.preset().equals("shopping")
                            && selected.history(),
                    "Retry lost the original chat request or the owner's setup choices");
        });
        waitForIdleSync();
        runOnMainSync(() -> {
            check(findLabel(activity.pane, "Claude is driving") != null,
                    "The original request did not activate after selection");
            click(activity.pane, "Stop");
        });
    }

    private void verifyOpenClaudeHandoff(FixtureActivity activity) {
        waitForIdleSync();
        var now = Instant.now();
        var line = new Attach("LMA-123", "fixture-attach", now.plusSeconds(250));
        runOnMainSync(() -> {
            activity.nextStart = new Started(new Permit(Mode.WATCH, UUID.randomUUID(), null, null, 7,
                    now.plusSeconds(850)), line);
            click(activity.pane, "Watch with Claude");
            var task = findLabel(activity.pane, "");
            check(task instanceof android.widget.EditText, "The manual setup task field was not shown");
            ((android.widget.EditText) task).setText("Read the fixture page");
            click(activity.pane, "Start");
        });
        waitForIdleSync();
        runOnMainSync(() -> {
            click(activity.pane, "Open Claude");
            Intent chooser = activity.launched;
            check(chooser != null && Intent.ACTION_CHOOSER.equals(chooser.getAction()),
                    "Open Claude must choose a handler outside the session browser");
            Intent link = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
            var excluded = chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS);
            check(link != null && Intent.ACTION_VIEW.equals(link.getAction())
                            && line.claudeLink().toASCIIString().equals(link.getDataString()),
                    "The external handler must get the same attach link");
            check(excluded != null && java.util.Arrays.asList(excluded).contains(
                            new ComponentName(activity, FixtureActivity.class)),
                    "The session browser was still an eligible handler");
        });
    }

    private static void click(View root, String label) {
        View target = findLabel(root, label);
        check(target != null, "Could not find " + label + " in the focused browser");
        target.performClick();
    }

    private static View findLabel(View view, String label) {
        if (view.isShown() && view instanceof TextView text && label.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup parent) {
            for (int index = 0; index < parent.getChildCount(); index++) {
                var match = findLabel(parent.getChildAt(index), label);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static final class FixtureActivity extends Activity implements Gateway {
        private BrowserSessionPane pane;
        private boolean selectedPage;
        private int starts;
        private Setup submitted;
        private Started nextStart;
        private Intent launched;

        @Override protected void onCreate(Bundle saved) {
            super.onCreate(saved);
            pane = new BrowserSessionPane(this, this,
                    work -> CompletableFuture.completedFuture(Outcome.refused("denied")), () -> selectedPage);
            setContentView(pane);
        }

        @Override protected void onResume() {
            super.onResume();
            pane.setResumed(true);
        }

        @Override protected void onPause() {
            pane.setResumed(false);
            super.onPause();
        }

        @Override protected void onDestroy() {
            pane.close();
            super.onDestroy();
        }

        @Override public void onTopResumedActivityChanged(boolean top) { pane.setTopResumed(top); }

        void showPickerPage(View view) {
            pane.addView(view, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        @Override public void startActivity(Intent intent) { launched = intent; }

        @Override public CompletableFuture<Started> start(Setup selection) {
            starts++;
            submitted = selection;
            return CompletableFuture.completedFuture(nextStart);
        }
        @Override public CompletableFuture<Started> resume(Started paused) { throw new AssertionError("Unexpected resume"); }
        @Override public CompletableFuture<UUID> approveAttach(UUID session, String reference, UUID request, UUID client) {
            throw new AssertionError("Unexpected attach");
        }
        @Override public Lease connect(Permit permit, Recipient kit) {
            check(nextStart != null && nextStart.permit().equals(permit), "Unexpected connection");
            return new Lease() {
                @Override public void pause() {}
                @Override public void close() {}
            };
        }
        @Override public void pause(UUID session, Pause reason) {}
        @Override public void stop() {}
    }
}
