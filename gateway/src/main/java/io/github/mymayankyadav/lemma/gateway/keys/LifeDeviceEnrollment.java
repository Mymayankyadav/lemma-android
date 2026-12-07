package io.github.mymayankyadav.lemma.gateway.keys;

import android.content.Context;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

/** Enrolls both existing A5 keys without exporting private key material. */
public final class LifeDeviceEnrollment {
    @FunctionalInterface
    public interface RegisterKey {
        JSONObject register(JSONObject fields) throws IOException;
    }

    public record Enrolled(UUID device, UUID deviceKey, String rulesKey, byte[] rulesSpki,
            CommandSigner signer) {
        public Enrolled { rulesSpki = rulesSpki.clone(); }
        @Override public byte[] rulesSpki() { return rulesSpki.clone(); }
    }

    @FunctionalInterface
    public interface CommandSigner {
        SignedDeviceResult sign(SignedDeviceResult.Context context, byte[] json) throws GeneralSecurityException;
    }

    private LifeDeviceEnrollment() {}

    public static Enrolled enroll(Context context, DeviceKeyGateway gateway, UUID owner, String token,
            String defaultsRevision, RegisterKey rpc) throws GeneralSecurityException, IOException {
        // Refuse Life enrollment on a phone without a secure lock.
        var keys = new AndroidDeviceKeys(context, true);
        var rules = keys.ensureRulesKey();
        var device = keys.ensureDeviceKey();
        var registration = gateway.register(owner, token, "Lemma Android");
        UUID id = registration.deviceId();
        if (!registration.deviceKey().equals(AppDevicePublicKey.encode(device.spki()))) {
            throw new GeneralSecurityException("A5 registration has changed");
        }
        UUID deviceKey = register(rpc, id, "device", device, null);
        register(rpc, id, "rules", rules, defaultsRevision);
        return new Enrolled(id, deviceKey, rules.keyId(), rules.spki(),
                (binding, bytes) -> gateway.signResult(registration, binding, bytes));
    }

    static UUID register(RegisterKey rpc, UUID deviceId, String purpose, AndroidDeviceKeys.PublicKeyInfo key,
            String defaultsRevision) throws IOException, GeneralSecurityException {
        JSONObject fields = new JSONObject();
        put(fields, "p_device_id", deviceId.toString());
        put(fields, "p_purpose", purpose);
        put(fields, "p_public_key", AppDevicePublicKey.encode(key.spki()));
        put(fields, "p_installed_defaults_revision", defaultsRevision);
        var receipt = rpc.register(fields);
        try {
            if (receipt != null && uuid(receipt, "device_id").equals(deviceId)
                    && "p256".equals(text(receipt, "algorithm")) && purpose.equals(text(receipt, "purpose"))
                    && key.keyId().equals(text(receipt, "key_id"))
                    && (defaultsRevision == null ? receipt.isNull("installed_defaults_revision")
                        : defaultsRevision.equals(text(receipt, "installed_defaults_revision")))) {
                return uuid(receipt, "id");
            }
        } catch (JSONException | IllegalArgumentException invalid) {
            throw new IOException("Invalid device enrollment receipt", invalid);
        }
        throw new IOException("Device enrollment did not match");
    }
}
