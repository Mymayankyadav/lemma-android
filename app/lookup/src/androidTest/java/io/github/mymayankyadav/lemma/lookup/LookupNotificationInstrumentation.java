package io.github.mymayankyadav.lemma.lookup;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.UpdateRequired;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Disposable, unlocked emulator only. Exercises the installed notification and service components. */
public final class LookupNotificationInstrumentation extends Instrumentation {
    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        start();
    }

    @Override public void onStart() {
        var result = new Bundle();
        try {
            verifyLaunchStopAndExpiry();
            result.putString("stream", "A11_LOOKUP_NOTIFICATION_PASS");
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError failed) {
            result.putString("stream", failed.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void verifyLaunchStopAndExpiry() throws Exception {
        Context app = getTargetContext();
        if (Build.VERSION.SDK_INT >= 33
                && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            getUiAutomation().grantRuntimePermission(app.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!LookupService.unlocked(app)) throw new AssertionError("The fixture needs an unlocked emulator");
        var notices = app.getSystemService(NotificationManager.class);
        check(notices != null, "Notification service is missing");

        var mismatched = new FakePhone(60, false);
        mismatched.receiptId = UUID.randomUUID();
        Activity review = reviewFromNotification(app, notices, mismatched);
        check(withAllow(review, Button::performClick), "The owner confirmation was not submitted");
        await(() -> mismatched.released.get() == 1, "The mismatched receipt was retained");
        check(mismatched.opened.get() == 0 && notification(notices, "lemma.lookup.window", null) == null,
                "An approval for another request started a window");
        runOnMainSync(review::finish);

        var updating = new FakePhone(60, false);
        updating.needsUpdate = true;
        Activity updateReview = reviewFromNotification(app, notices, updating);
        check(withAllow(updateReview, Button::performClick), "The owner confirmation was not submitted");
        await(() -> showsText(updateReview, "This feature needs a Lemma update."),
                "The approval route refusal did not report a Lemma update");
        check(!withAllow(updateReview, button -> true) && updating.opened.get() == 0
                        && notification(notices, "lemma.lookup.window", null) == null,
                "The unavailable Core route left an enabled approval or started a window");
        runOnMainSync(updateReview::finish);

        var revokedAtStart = new FakePhone(60, false);
        verifyRejectedStart(app, notices, revokedAtStart, () -> revokedAtStart.current.set(false));
        var expiredAtStart = new FakePhone(1, false);
        verifyRejectedStart(app, notices, expiredAtStart, () -> {
            long remaining = Duration.between(Instant.now(), expiredAtStart.grantEnd).toMillis();
            SystemClock.sleep(Math.max(0, Math.min(remaining + 5, 1_000)));
        });

        var stop = new FakePhone(60, true);
        openFromNotification(app, notices, stop);
        verifyClearRequests(app, notices);
        var active = notification(notices, "lemma.lookup.window", null);
        check(active != null && (active.getNotification().flags & Notification.FLAG_ONGOING_EVENT) != 0,
                "The service did not post an ongoing notification");
        var action = stopAction(active.getNotification());
        check(action != null, "The ongoing notification has no Stop action");
        action.send();
        await(() -> stop.stops.get() == 1 && stop.closed.get() == 1
                && notification(notices, "lemma.lookup.window", null) == null, "Stop did not close the service window");
        check(stop.stopSawOpen.get(), "The lookup lease was removed before Stop could revoke its epoch");

        var older = new FakePhone(60, false);
        var newer = new FakePhone(60, false);
        openFromNotification(app, notices, older);
        openFromNotification(app, notices, newer);
        check(older.closed.get() == 0, "opening the newer grant closed the older one");
        newer.current.set(false);
        await(() -> newer.closed.get() == 1 && older.closed.get() == 0,
                "revoking the newer grant disrupted the older window");
        var remaining = notification(notices, "lemma.lookup.window", null);
        check(remaining != null, "revoking one grant removed the shared Stop control");
        stopAction(remaining.getNotification()).send();
        await(() -> older.stops.get() == 1 && older.closed.get() == 1,
                "shared Stop did not revoke the remaining grant");

        var dismissed = new FakePhone(60, false);
        openFromNotification(app, notices, dismissed);
        var shown = notification(notices, "lemma.lookup.window", null);
        check(shown != null && shown.getNotification().deleteIntent != null,
                "Dismissing the notification does not stop the window");
        shown.getNotification().deleteIntent.send();
        await(() -> dismissed.stops.get() == 1 && dismissed.closed.get() == 1
                && notification(notices, "lemma.lookup.window", null) == null,
                "Dismissal left a window with no owner-visible Stop");

        var expires = new FakePhone(8, false);
        openFromNotification(app, notices, expires);
        await(() -> expires.closed.get() == 1 && notification(notices, "lemma.lookup.window", null) == null,
                "Expiry did not close the service window");
        check(expires.stops.get() == 0, "Expiry unexpectedly stopped other windows");

        var signedOut = new FakePhone(60, false);
        openFromNotification(app, notices, signedOut);
        signedOut.current.set(false);
        await(() -> signedOut.closed.get() == 1 && notification(notices, "lemma.lookup.window", null) == null,
                "An idle lookup window survived sign-out");
        check(signedOut.stops.get() == 0, "Sign-out sent a Stop using a stale account");
    }

    private void verifyClearRequests(Context app, NotificationManager notices) {
        var request = new FakePhone(60, false).request;
        String timerChannel = "fixture.timer";
        runOnMainSync(() -> {
            LookupService.notifyRequest(app, request);
            notices.createNotificationChannel(new NotificationChannel(timerChannel, "Fixture timer",
                    NotificationManager.IMPORTANCE_LOW));
            notices.notify(40902, new Notification.Builder(app, timerChannel)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle("Fixture timer").build());
        });
        await(() -> notification(notices, "lemma.lookup.requests", request.id().toString()) != null
                && notification(notices, timerChannel, null) != null, "The request and timer notices were not posted");
        runOnMainSync(() -> LookupService.clearRequests(app));
        await(() -> notification(notices, "lemma.lookup.requests", request.id().toString()) == null,
                "A6 request cleanup left the pending lookup notice active");
        check(notification(notices, timerChannel, null) != null && notification(notices, "lemma.lookup.window", null) != null,
                "Lookup request cleanup removed an unrelated timer or the active lookup Stop control");
        notices.cancel(40902);
    }

    private void verifyRejectedStart(Context app, NotificationManager notices, FakePhone fake, Runnable afterDispatch)
            throws Exception {
        var dispatched = new AtomicBoolean();
        var foregroundAtValidation = new AtomicBoolean();
        fake.currentSignal = () -> {
            if (dispatched.get()) {
                var service = lookupService(app);
                foregroundAtValidation.set(service != null && service.foreground);
            }
            return fake.current.get();
        };
        var review = reviewFromNotification(app, notices, fake);
        check(withAllow(review, button -> {
            boolean clicked = button.performClick();
            dispatched.set(review.isFinishing());
            // The service command runs on the same main looper after this click completes.
            afterDispatch.run();
            return clicked;
        }), "The owner confirmation was not submitted");
        check(dispatched.get(), "The approval did not dispatch a service start");
        await(() -> fake.released.get() == 1 && lookupService(app) == null
                        && notification(notices, "lemma.lookup.window", null) == null,
                "The rejected startup did not release and stop the service");
        check(foregroundAtValidation.get(), "The service checked authority before completing foreground startup");
        check(fake.opened.get() == 0 && fake.reads.get() == 0 && fake.stops.get() == 0,
                "The rejected startup granted access or stopped another window");
    }

    @SuppressWarnings("deprecation") // Android exposes the caller's own services to this fixture.
    private static ActivityManager.RunningServiceInfo lookupService(Context app) {
        var manager = app.getSystemService(ActivityManager.class);
        var component = new ComponentName(app, LookupService.class);
        for (var service : manager.getRunningServices(Integer.MAX_VALUE)) {
            if (component.equals(service.service)) return service;
        }
        return null;
    }

    private void openFromNotification(Context app, NotificationManager notices, FakePhone fake) throws Exception {
        Activity approval = reviewFromNotification(app, notices, fake);
        check(withAllow(approval, Button::performClick), "The owner confirmation was not submitted");
        await(() -> fake.opened.get() == 1 && notification(notices, "lemma.lookup.window", null) != null,
                "Confirming the notification did not start the foreground service");
    }

    private Activity reviewFromNotification(Context app, NotificationManager notices, FakePhone fake) throws Exception {
        runOnMainSync(() -> LookupService.install(fake));
        ActivityMonitor monitor = addMonitor(LookupApprovalActivity.class.getName(), null, false);
        runOnMainSync(() -> LookupService.notifyRequest(app, fake.request));
        await(() -> notification(notices, "lemma.lookup.requests", fake.request.id().toString()) != null,
                "The lookup request notification was not posted");
        var requested = notification(notices, "lemma.lookup.requests", fake.request.id().toString());
        check(requested != null, "The lookup request notification was not posted");
        PendingIntent review = requested.getNotification().contentIntent;
        check(review != null && fake.opened.get() == 0, "A request auto-started a window");
        if (Build.VERSION.SDK_INT >= 34) {
            var options = ActivityOptions.makeBasic();
            options.setPendingIntentBackgroundActivityStartMode(Build.VERSION.SDK_INT >= 36
                    ? ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    : ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            review.send(app, 0, new Intent(), null, null, null, options.toBundle());
        } else {
            review.send();
        }
        var approval = waitForMonitorWithTimeout(monitor, 5_000);
        check(approval != null, "Tapping the notification did not open the approval Activity");
        check(fake.opened.get() == 0, "Tapping the notification alone granted access");
        if (fake.deferFirstRequest) {
            await(() -> fake.requests.get() == 1, "The app did not load the request");
            var dialog = new AlertDialog[1];
            runOnMainSync(() -> dialog[0] = new AlertDialog.Builder(approval).setTitle("Fixture focus change").show());
            await(() -> !hasFocus(approval), "The approval Activity retained focus over the fixture dialog");
            fake.deferred.complete(fake.request);
            runOnMainSync(() -> dialog[0].dismiss());
            await(() -> fake.requests.get() == 2, "The app did not reload the request after regaining focus");
        }
        await(() -> withAllow(approval, button -> true), "The app did not present the exact pending approval");
        return approval;
    }

    private boolean withAllow(Activity approval, Predicate<Button> action) {
        boolean[] found = new boolean[1];
        runOnMainSync(() -> {
            var matches = new ArrayList<View>();
            approval.getWindow().getDecorView().findViewsWithText(matches, "Allow 15 min", View.FIND_VIEWS_WITH_TEXT);
            for (var view : matches) {
                if (view instanceof Button button && button.isEnabled() && approval.hasWindowFocus()) {
                    found[0] = action.test(button);
                    return;
                }
            }
        });
        return found[0];
    }

    private boolean hasFocus(Activity approval) {
        boolean[] hasFocus = new boolean[1];
        runOnMainSync(() -> hasFocus[0] = approval.hasWindowFocus());
        return hasFocus[0];
    }

    private boolean showsText(Activity activity, String expected) {
        var visible = new AtomicBoolean();
        runOnMainSync(() -> {
            var matches = new ArrayList<View>();
            activity.getWindow().getDecorView().findViewsWithText(matches, expected, View.FIND_VIEWS_WITH_TEXT);
            visible.set(matches.stream().anyMatch(view -> view instanceof TextView text && expected.contentEquals(text.getText())));
        });
        return visible.get();
    }

    private static StatusBarNotification notification(NotificationManager manager, String channel, String tag) {
        for (var active : manager.getActiveNotifications()) {
            if (channel.equals(active.getNotification().getChannelId()) && java.util.Objects.equals(tag, active.getTag())) {
                return active;
            }
        }
        return null;
    }

    private static PendingIntent stopAction(Notification notification) {
        if (notification.actions == null) return null;
        for (var action : notification.actions) {
            if ("Stop".contentEquals(action.title)) return action.actionIntent;
        }
        return null;
    }

    private static void await(BooleanSupplier condition, String failure) {
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(50);
        }
        throw new AssertionError(failure);
    }

    private static void check(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }

    private static final class FakePhone implements LookupService.Runtime {
        final AccessRequest request = new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Fixture chat", Mode.LOOKUP,
                "lookup", null, List.of("fixtures"), "", 15, Instant.now().plusSeconds(60));
        final AtomicInteger opened = new AtomicInteger(), closed = new AtomicInteger(), stops = new AtomicInteger(),
                reads = new AtomicInteger();
        final AtomicInteger requests = new AtomicInteger(), released = new AtomicInteger();
        final AtomicBoolean current = new AtomicBoolean(true), stopSawOpen = new AtomicBoolean();
        final CompletableFuture<AccessRequest> deferred = new CompletableFuture<>();
        final int seconds;
        final boolean deferFirstRequest;
        UUID receiptId = request.id();
        Instant grantEnd;
        BooleanSupplier currentSignal = current::get;
        boolean needsUpdate;

        FakePhone(int seconds, boolean deferFirstRequest) {
            this.seconds = seconds;
            this.deferFirstRequest = deferFirstRequest;
        }

        @Override public CompletableFuture<LookupService.Review> pending(UUID id) {
            check(request.id().equals(id), "Opened the wrong request");
            var pending = requests.incrementAndGet() == 1 && deferFirstRequest
                    ? deferred : CompletableFuture.completedFuture(request);
            return pending.thenApply(selected -> new LookupService.Review(selected, () -> true, () -> approve(selected)));
        }

        private CompletableFuture<LookupService.Authorized> approve(AccessRequest selected) {
            check(request.equals(selected), "Confirmed the wrong request");
            if (needsUpdate) {
                var result = new CompletableFuture<LookupService.Authorized>();
                result.completeExceptionally(new CompletionException(new UpdateRequired(null)));
                return result;
            }
            grantEnd = Instant.now().plusSeconds(seconds);
            var permit = new Permit(Mode.LOOKUP, null, request.client(), UUID.randomUUID(), 1,
                    grantEnd);
            var approval = new LookupWindow.Approval(permit, request.minutes(), Set.of("fixtures"));
            return CompletableFuture.completedFuture(new LookupService.Authorized(receiptId, approval, (local, recipient) -> {
                check(permit.equals(local), "The service changed the approved scope");
                opened.incrementAndGet();
                return closed::incrementAndGet;
            }, (recipe, arguments) -> {
                reads.incrementAndGet();
                return CompletableFuture.completedFuture("Fixture result");
            }, true, currentSignal,
                    () -> {
                        stopSawOpen.set(opened.get() == 1 && closed.get() == 0);
                        stops.incrementAndGet();
                    }, released::incrementAndGet));
        }
    }
}
