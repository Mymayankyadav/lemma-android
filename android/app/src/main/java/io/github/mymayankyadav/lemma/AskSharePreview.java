package io.github.mymayankyadav.lemma;

/** Holds one prepared attachment until Owner dismissal or explicit continuation to the Companion. */
final class AskSharePreview {
    interface Companion {
        boolean openHandoff(String text, byte[] jpeg);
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

    AskSharePreview(Companion companion) {
        this.companion = companion;
    }

    void show(Attachment prepared) {
        attachment = prepared;
    }

    Attachment attachment() {
        return attachment;
    }

    void dismiss() {
        attachment = null;
    }

    boolean ownerContinues() {
        if (attachment == null || !companion.openHandoff(attachment.text(), attachment.jpeg())) return false;
        dismiss();
        return true;
    }
}
