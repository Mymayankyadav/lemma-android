package io.github.mymayankyadav.lemma;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Holds one prepared attachment until Owner dismissal or explicit continuation to the Companion. */
final class AskSharePreview {
    interface Companion {
        void openHandoff(String text, byte[] jpeg, BooleanSupplier current, Consumer<Boolean> delivered);
    }

    record Attachment(String text, byte[] jpeg) {
        Attachment {
            jpeg = jpeg == null ? null : jpeg.clone();
        }

        @Override public byte[] jpeg() {
            return jpeg == null ? null : jpeg.clone();
        }
    }

    private final Companion companion;
    private Attachment attachment;
    private long generation;
    private boolean pending;

    AskSharePreview(Companion companion) {
        this.companion = companion;
    }

    void show(Attachment prepared) {
        dismiss();
        attachment = prepared;
    }

    Attachment attachment() {
        return attachment;
    }

    void dismiss() {
        generation++;
        pending = false;
        attachment = null;
    }

    boolean ownerContinues(Consumer<Boolean> completed) {
        if (attachment == null || pending) return false;
        Attachment draft = attachment;
        long request = ++generation;
        pending = true;
        BooleanSupplier current = () -> pending && request == generation && attachment == draft;
        Consumer<Boolean> delivered = accepted -> {
            if (!current.getAsBoolean()) return;
            pending = false;
            generation++;
            if (Boolean.TRUE.equals(accepted)) attachment = null;
            completed.accept(Boolean.TRUE.equals(accepted));
        };
        try {
            companion.openHandoff(draft.text(), draft.jpeg(), current, delivered);
        } catch (RuntimeException unavailable) {
            delivered.accept(false);
        }
        return true;
    }
}
