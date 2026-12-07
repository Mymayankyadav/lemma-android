package io.github.mymayankyadav.lemma.browser.securefill;

import java.util.concurrent.atomic.AtomicBoolean;

public final class AutofillPromptGateTest {
    public static void main(String[] args) {
        var gate = new AutofillPromptGate("vault/AutofillService", 7, 2_000);
        check(!owns(gate, true, "vault/AutofillService", 7, true, false, true), "A pending request alone is not trusted focus");
        gate.inputShown();
        check(owns(gate, true, "vault/AutofillService", 7, true, true, false), "The real platform picker belongs to this field");
        gate.inputHidden();
        check(owns(gate, true, "vault/AutofillService", 7, true, false, true), "Vault authentication may take over the same visible task");
        check(!owns(gate, true, "vault/AutofillService", 7, true, false, false), "A foreign Activity is not vault authentication");
        check(!owns(gate, true, "other/Service", 7, true, false, true), "Changing the selected provider retires ownership");
        check(!owns(gate, true, "vault/AutofillService", 8, true, false, true), "Another task cannot claim this request");
        check(!owns(gate, true, "vault/AutofillService", 7, false, false, true), "Home or a hidden task ends ownership");
        check(!owns(gate, false, "vault/AutofillService", 7, true, false, true), "Stop or switch-off ends ownership");
        check(!gate.owns(2_000, true, true, true, "vault/AutofillService", 7, true, false, true), "Authentication has a fixed deadline");
        check(!gate.owns(1_000, true, false, true, "vault/AutofillService", 7, true, false, true), "Lock ends ownership");
        check(!gate.owns(1_000, true, true, false, "vault/AutofillService", 7, true, false, true), "Split-screen is not a trusted focus handoff");
        gate.retire();
        gate.inputShown();
        check(!owns(gate, true, "vault/AutofillService", 7, true, false, true), "A delayed callback cannot revive an ended request");
        dispatchedPromptKeepsOnlyItsLiveHostAuthority();
        olderPlatformPickerRequiresLiveHost();
        System.out.println("A19_AUTOFILL_PROMPT_PASS");
    }

    private static void olderPlatformPickerRequiresLiveHost() {
        var gate = new AutofillPromptGate("vault/AutofillService", 7, 2_000);
        var activity = new Object();
        var foreground = new AtomicBoolean(true);
        var unregister = io.github.mymayankyadav.lemma.browser.session.TrustedBrowserPrompt
                .registerForeground(activity, foreground::get);
        var visible = (java.util.function.BooleanSupplier) () ->
                io.github.mymayankyadav.lemma.browser.session.TrustedBrowserPrompt.hostForeground(activity);
        try {
            check(!owns(gate, true, "vault/AutofillService", 7, visible.getAsBoolean(), true, false),
                    "Foreground alone cannot stand in for the platform picker");
            gate.inputShown();
            check(owns(gate, true, "vault/AutofillService", 7, visible.getAsBoolean(), true, false),
                    "A shown in-window picker may maintain the active field on API 31");
            foreground.set(false);
            check(!owns(gate, true, "vault/AutofillService", 7, visible.getAsBoolean(), true, false),
                    "Leaving the foreground cancels the API 31 picker");
            foreground.set(true);
            check(!owns(gate, true, "vault/AutofillService", 7, visible.getAsBoolean(), false, false),
                    "API 31 cannot authorize a foreign activity");
            gate.inputHidden();
            check(!owns(gate, true, "vault/AutofillService", 7, visible.getAsBoolean(), true, false),
                    "A hidden picker no longer owns focus");
        } finally { unregister.run(); }
    }

    private static void dispatchedPromptKeepsOnlyItsLiveHostAuthority() {
        String provider = "vault/AutofillService";
        var activeStep = new AtomicBoolean(true);
        var settingsEnabled = new AtomicBoolean(true);
        var geckoFocused = new AtomicBoolean(true);
        var authority = new AutofillRequestAuthority(() -> activeStep.get() && settingsEnabled.get(), geckoFocused::get);
        var gate = new AutofillPromptGate(provider, 7, 2_000);

        check(authority.canDispatch(), "Starting Android Autofill requires the live Gecko target");
        gate.inputShown();
        gate.inputHidden();
        geckoFocused.set(false);
        check(!authority.canDispatch(), "A vault window cannot dispatch another Autofill request");
        check(owns(gate, authority.canMaintainPrompt(), provider, 7, true, false, true),
                "The verified provider can keep its dispatched request while Gecko loses focus");
        check(!owns(gate, authority.canMaintainPrompt(), provider, 7, true, false, false),
                "Losing Gecko focus to another Activity cannot keep the request");

        activeStep.set(false);
        check(!owns(gate, authority.canMaintainPrompt(), provider, 7, true, false, true), "Stop withdraws the pending picker");
        activeStep.set(true);
        check(!authority.canMaintainPrompt(), "A retired step cannot revive when a host becomes available");

        var switchedOff = new AutofillRequestAuthority(settingsEnabled::get, () -> true);
        check(switchedOff.canDispatch(), "The current password rule permits dispatch");
        settingsEnabled.set(false);
        check(!switchedOff.canMaintainPrompt(), "Switching off passwords retires the picker");

        var ended = new AutofillRequestAuthority(() -> true, () -> true);
        check(ended.canDispatch(), "The active request can dispatch before the operation ends");
        ended.retire();
        check(!ended.canMaintainPrompt() && !ended.canDispatch(), "Cancellation or completion retires both capabilities");
    }

    private static boolean owns(AutofillPromptGate gate, boolean current, String service, int task,
            boolean visible, boolean host, boolean provider) {
        return gate.owns(1_000, current, true, true, service, task, visible, host, provider);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
