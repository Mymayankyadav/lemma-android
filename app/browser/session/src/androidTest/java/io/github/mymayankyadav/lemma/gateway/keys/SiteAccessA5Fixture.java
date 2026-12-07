package io.github.mymayankyadav.lemma.gateway.keys;

import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.UUID;

/** Runs A5's result signer with an ephemeral P-256 key and a local enrollment response. */
public record SiteAccessA5Fixture(String deviceKey, LifeDeviceEnrollment.CommandSigner signer) {
    public static SiteAccessA5Fixture create(UUID owner, UUID device) throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        var keys = new DeviceKeyGateway.KeyOperations() {
            @Override public byte[] ensurePublicKey() { return pair.getPublic().getEncoded(); }

            @Override public byte[] sign(byte[] payload) throws java.security.GeneralSecurityException {
                var signature = Signature.getInstance("SHA256withECDSA");
                signature.initSign(pair.getPrivate());
                signature.update(LocalKeyRegistration.message(LocalKeyRegistration.Purpose.DEVICE_RESULT, payload));
                return signature.sign();
            }
        };
        var gateway = new DeviceKeyGateway(true, keys, (account, token, key, label) -> {
            if (!owner.equals(account)) throw new AssertionError("Unexpected owner");
            return device;
        });
        var registered = gateway.register(owner, "fixture-token", "Fixture phone");
        return new SiteAccessA5Fixture(registered.deviceKey(), (context, result) -> gateway.signResult(registered, context, result));
    }
}
