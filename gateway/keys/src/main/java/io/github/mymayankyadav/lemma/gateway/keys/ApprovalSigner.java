package io.github.mymayankyadav.lemma.gateway.keys;

import java.util.function.Consumer;

/** Signs an approval only after the owner authorizes its individual prompt. */
public interface ApprovalSigner {
    @FunctionalInterface
    interface Cancellation {
        void cancel();
    }

    sealed interface Result permits Signed, Refusal {}

    record Signed(String keyId, String signatureDerBase64) implements Result {}

    enum Refusal implements Result { DECLINED, REENROLLMENT_REQUIRED }

    /** Call on the main thread. Completion is asynchronous and occurs once, on the main thread. */
    Cancellation sign(ApprovalFrame frame, Consumer<Result> completion);
}
