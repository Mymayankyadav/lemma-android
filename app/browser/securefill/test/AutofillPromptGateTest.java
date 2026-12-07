package io.github.mymayankyadav.lemma.browser.securefill;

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
        System.out.println("A19_AUTOFILL_PROMPT_PASS");
    }

    private static boolean owns(AutofillPromptGate gate, boolean current, String service, int task,
            boolean visible, boolean host, boolean provider) {
        return gate.owns(1_000, current, true, true, service, task, visible, host, provider);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
