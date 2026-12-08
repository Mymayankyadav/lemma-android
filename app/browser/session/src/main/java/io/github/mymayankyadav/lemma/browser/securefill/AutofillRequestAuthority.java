package io.github.mymayankyadav.lemma.browser.securefill;

import java.util.function.BooleanSupplier;

/** Keeps one dispatched picker tied to its original live step and password policy. */
final class AutofillRequestAuthority {
    private final BooleanSupplier hostCurrent;
    private final BooleanSupplier nativeTargetCurrent;
    private volatile boolean retired;

    AutofillRequestAuthority(BooleanSupplier hostCurrent, BooleanSupplier nativeTargetCurrent) {
        this.hostCurrent = hostCurrent;
        this.nativeTargetCurrent = nativeTargetCurrent;
    }

    boolean canDispatch() {
        return canMaintainPrompt() && nativeTargetCurrent.getAsBoolean() && !retired;
    }

    boolean canMaintainPrompt() {
        if (!retired && !hostCurrent.getAsBoolean()) retire();
        return !retired;
    }

    void retire() { retired = true; }
}
