package io.github.mymayankyadav.lemma.gateway;

import java.util.Base64;

/** Instrumentation only. Decode the same masked JPEG carried by the signed device result. */
public final class FixtureDriveImage {
    private FixtureDriveImage() {}
    public static byte[] bytes(CommandGateway.Outcome outcome) {
        return Base64.getDecoder().decode(outcome.imageBase64());
    }
}
