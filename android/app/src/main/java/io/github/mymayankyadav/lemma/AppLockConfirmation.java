package io.github.mymayankyadav.lemma;

import java.util.function.Consumer;

/** One request, including terminal prompt callbacks and activity teardown, on the UI thread. */
final class AppLockConfirmation {
    interface Device {
        int apiLevel();
        boolean isActive();
        boolean hasSecureScreenLock();
        void authenticate(Consumer<Boolean> result);
        void cancelPrompt();
    }

    private final Device device;
    private final Consumer<Boolean> result;
    private boolean finished;

    AppLockConfirmation(Device device, Consumer<Boolean> result) {
        this.device = device;
        this.result = result;
    }

    void start() {
        if (finished) return;
        try {
            if (device.apiLevel() < 30 || !device.isActive() || !device.hasSecureScreenLock()) {
                finish(false);
                return;
            }
            if (!finished) device.authenticate(authenticated -> finish(Boolean.TRUE.equals(authenticated)));
        } catch (RuntimeException unavailable) {
            cancel();
        }
    }

    void cancel() {
        if (finished) return;
        finished = true;
        try {
            device.cancelPrompt();
        } catch (RuntimeException unavailable) {
            // The request is already closed even if the system prompt could not be dismissed.
        }
        result.accept(false);
    }

    private void finish(boolean authenticated) {
        if (finished) return;
        finished = true;
        try {
            authenticated = authenticated && device.isActive() && device.hasSecureScreenLock();
        } catch (RuntimeException unavailable) {
            authenticated = false;
        }
        result.accept(authenticated);
    }
}
