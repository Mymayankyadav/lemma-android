package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;

import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalDecision.Failure;

public final class SiteAccessApprovalDecisionTest {
    public static void main(String[] arguments) {
        firstDrawStartsTheGuardAndTimeout();
        commandDeadlineDoesNotWaitForFirstDraw();
        timeoutDuringSigningCancelsAndRefuses();
        onlyAnOwnerCanStartOrFinishSigning();
        signatureWaitsForTheBrowserFocus();
        declineAndLifecycleCancellationRetireQueuedSignatures();
        cancellationDuringSignerStartupReachesTheSystemRequest();
        cancelledAndUnavailableSignersRefuse();
        System.out.println("A20 sheet decision tests passed (8)");
    }

    private static void firstDrawStartsTheGuardAndTimeout() {
        var fixture = new Fixture();
        fixture.advance(200_000);
        fixture.approve();
        fixture.decision.decline();
        check(fixture.signs == 0 && fixture.completion == null && fixture.decision.nextUpdateMillis() == 0,
                "Approval started before the sheet drew");
        fixture.present();
        check(fixture.decision.nextUpdateMillis() == 400, "The tap guard did not begin at presentation");
        fixture.advance(399);
        fixture.approve();
        fixture.decision.decline();
        check(fixture.signs == 0 && fixture.completion == null, "An early tap was accepted");
        fixture.advance(1);
        check(fixture.decision.canApprove() && fixture.decision.canDecline(), "The controls stayed guarded");
        fixture.advance(119_599);
        fixture.present();
        check(fixture.decision.remainingMillis() == 1 && fixture.completion == null, "Redraw reset the approval deadline");
        fixture.advance(1);
        check(fixture.completion.equals(new Completion(null, Failure.TIMEOUT)), "The sheet survived two minutes");
    }

    private static void timeoutDuringSigningCancelsAndRefuses() {
        var fixture = ready();
        fixture.approve();
        fixture.approve();
        check(fixture.signs == 1 && fixture.decision.isAuthenticating(), "A second tap started another signature");
        fixture.advance(119_600);
        check(fixture.nativeRequest.isCancelled(), "Timeout did not cancel the native prompt");
        fixture.deliverCallbacks();
        check(fixture.completion.equals(new Completion(null, Failure.TIMEOUT)), "Timeout did not refuse approval");

        fixture = ready();
        fixture.approve();
        fixture.nativeRequest.complete("signature");
        fixture.now += 119_600;
        fixture.deliverCallbacks();
        check(fixture.completion.equals(new Completion(null, Failure.TIMEOUT)), "A delayed signature crossed the deadline");
    }

    private static void commandDeadlineDoesNotWaitForFirstDraw() {
        var undrawn = new Fixture(500);
        check(undrawn.decision.nextUpdateMillis() == 500, "The lease deadline needs a timer before first draw");
        undrawn.advance(500);
        check(undrawn.completion.equals(new Completion(null, Failure.TIMEOUT)), "First draw extended the command deadline");

        var signing = new Fixture(1_200);
        signing.advance(500);
        signing.present();
        signing.advance(400);
        signing.approve();
        signing.advance(300);
        signing.deliverCallbacks();
        check(signing.nativeRequest.isCancelled() && signing.completion.equals(new Completion(null, Failure.TIMEOUT)),
                "A queued request kept signing beyond its delivery cutoff");
    }

    private static void onlyAnOwnerCanStartOrFinishSigning() {
        var fixture = ready();
        fixture.ownerPresent = false;
        fixture.approve();
        check(fixture.signs == 0 && fixture.completion.equals(new Completion(null, Failure.DECLINED)),
                "Signing started without the active owner");

        fixture = ready();
        fixture.approve();
        fixture.nativeRequest.complete("signature");
        fixture.ownerPresent = false;
        fixture.deliverCallbacks();
        check(fixture.completion.equals(new Completion(null, Failure.DECLINED)), "An old owner check approved a signature");

        var checkedAtDeadline = ready();
        checkedAtDeadline.approve();
        checkedAtDeadline.nativeRequest.complete("signature");
        checkedAtDeadline.checkOwner = () -> {
            checkedAtDeadline.now += 119_600;
            return true;
        };
        checkedAtDeadline.deliverCallbacks();
        check(checkedAtDeadline.completion.equals(new Completion(null, Failure.TIMEOUT)),
                "A signature was accepted after the owner recheck crossed the deadline");
    }

    private static void signatureWaitsForTheBrowserFocus() {
        var fixture = ready();
        fixture.approve();
        fixture.focused = false;
        fixture.nativeRequest.complete("signature");
        fixture.deliverCallbacks();
        check(fixture.completion == null && fixture.decision.isAuthenticating(), "A signature was released in SystemUI");
        fixture.focused = true;
        fixture.decision.refresh();
        check(fixture.completion.equals(new Completion("signature", null)) && !fixture.decision.isAuthenticating(),
                "The current owner never received the signature");
    }

    private static void declineAndLifecycleCancellationRetireQueuedSignatures() {
        var fixture = ready();
        fixture.approve();
        fixture.nativeRequest.complete("queued signature");
        fixture.decision.decline();
        fixture.deliverCallbacks();
        check(fixture.completion.equals(new Completion(null, Failure.DECLINED)), "Don't released a queued signature");

        fixture = ready();
        fixture.approve();
        fixture.focused = false;
        fixture.nativeRequest.complete("signature awaiting focus");
        fixture.deliverCallbacks();
        fixture.decision.dismiss();
        fixture.focused = true;
        fixture.decision.refresh();
        check(fixture.completion.equals(new Completion(null, Failure.DECLINED)), "A detached sheet approved on focus return");

        fixture = ready();
        fixture.approve();
        fixture.decision.dismiss();
        check(fixture.nativeRequest.isCancelled(), "Lifecycle cancellation did not reach the native request");
        fixture.deliverCallbacks();
        check(fixture.completion.equals(new Completion(null, Failure.DECLINED)), "A cancelled signer changed the refusal");
    }

    private static void cancellationDuringSignerStartupReachesTheSystemRequest() {
        var fixture = ready();
        fixture.decision.approve(() -> {
            fixture.decision.dismiss();
            return fixture.nativeRequest;
        });
        check(fixture.nativeRequest.isCancelled() && fixture.completion.equals(new Completion(null, Failure.DECLINED)),
                "A request created as the sheet closed kept running");
    }

    private static void cancelledAndUnavailableSignersRefuse() {
        var fixture = ready();
        fixture.approve();
        fixture.nativeRequest.complete(null);
        fixture.deliverCallbacks();
        check(fixture.completion.equals(new Completion(null, Failure.DECLINED)), "A null cancellation approved the site");

        fixture = ready();
        fixture.approve();
        fixture.nativeRequest.completeExceptionally(new IllegalStateException("System prompt unavailable"));
        fixture.deliverCallbacks();
        check(fixture.completion.equals(new Completion(null, Failure.INVALID)), "A signing error approved the site");
    }

    private static Fixture ready() {
        var fixture = new Fixture();
        fixture.present();
        fixture.advance(400);
        return fixture;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record Completion(String signature, Failure refusal) {}

    private static final class Fixture {
        private long now;
        private boolean focused = true;
        private boolean ownerPresent = true;
        private java.util.function.BooleanSupplier checkOwner = () -> ownerPresent;
        private int signs;
        private Completion completion;
        private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
        private final CompletableFuture<String> nativeRequest = new CompletableFuture<>();
        private final SiteAccessApprovalDecision<String> decision;

        Fixture() { this(Long.MAX_VALUE); }

        Fixture(long answerBy) {
            decision = new SiteAccessApprovalDecision<>(
                    () -> now, callbacks::add, () -> focused, () -> checkOwner.getAsBoolean(), () -> {}, (signature, refusal) -> {
                        check(completion == null, "The sheet responded more than once");
                        completion = new Completion(signature, refusal);
                    }, answerBy);
        }

        void present() { decision.presented(now); }

        void approve() {
            decision.approve(() -> {
                signs++;
                return nativeRequest;
            });
        }

        void advance(long millis) {
            now += millis;
            decision.refresh();
        }

        void deliverCallbacks() {
            while (!callbacks.isEmpty()) callbacks.remove().run();
        }
    }
}
