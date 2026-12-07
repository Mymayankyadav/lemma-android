package io.github.mymayankyadav.lemma.gateway.keys;

import static io.github.mymayankyadav.lemma.gateway.WireValues.put;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.json.JSONException;
import org.json.JSONObject;

/** Exercise the real A5/first-party RPC enrollment boundary with two synthetic public keys. */
public final class LifeDeviceEnrollmentTest {
    private static final UUID OWNER = new UUID(0, 1), APP_DEVICE = new UUID(0, 2),
            DEVICE_KEY = new UUID(0, 3), RULES_KEY = new UUID(0, 4);
    private static final String FIRST_DEFAULTS = "a".repeat(64), NEXT_DEFAULTS = "b".repeat(64);
    private static final String TOKEN = "enrollment-test-token";

    public static void main(String[] args) throws Exception {
        bothKeysEnrollAndDefaultsAreRefreshed();
        rejectsMismatchedReceipts();
        rejectsReusedKeysBeforeRegistration();
        System.out.println("A6_LIFE_ENROLLMENT_PASS");
    }

    private static void bothKeysEnrollAndDefaultsAreRefreshed() throws Exception {
        var core = new FakeCore();
        var first = core.enroll(FIRST_DEFAULTS);
        var next = core.enroll(NEXT_DEFAULTS);
        check(core.events.equals(List.of("app", "device", "rules", "app", "device", "rules")),
                "Life keys must be registered after the A5 app device");
        check(first.device().equals(APP_DEVICE) && first.deviceKey().equals(DEVICE_KEY)
                && next.device().equals(APP_DEVICE) && next.deviceKey().equals(DEVICE_KEY)
                && first.rulesKey().equals(core.rules.keyId()) && next.rulesKey().equals(first.rulesKey()),
                "Updating defaults should retain the app device and both key identities");
        check(core.defaults.equals(List.of(FIRST_DEFAULTS, NEXT_DEFAULTS)),
                "The rules enrollment did not receive the revised defaults");
    }

    private static void rejectsMismatchedReceipts() throws Exception {
        List<UnaryOperator<JSONObject>> invalid = List.of(
                receipt -> put(receipt, "device_id", OWNER.toString()),
                receipt -> put(receipt, "purpose", "device"),
                receipt -> put(receipt, "algorithm", "other"),
                receipt -> put(receipt, "key_id", "0".repeat(64)),
                receipt -> put(receipt, "installed_defaults_revision", NEXT_DEFAULTS),
                receipt -> put(receipt, "id", DEVICE_KEY.toString()));
        for (var tampered : invalid) {
            var core = new FakeCore();
            core.rulesReceipt = tampered;
            try {
                core.enroll(FIRST_DEFAULTS);
                throw new AssertionError("Mismatched enrollment receipt was accepted");
            } catch (IOException expected) {
                check(core.events.equals(List.of("app", "device", "rules")),
                        "Rejection must follow checking both enrollment receipts");
            }
        }
    }

    private static void rejectsReusedKeysBeforeRegistration() throws Exception {
        var core = new FakeCore();
        try {
            LifeDeviceEnrollment.enroll(core.gateway, OWNER, TOKEN, FIRST_DEFAULTS, core::register,
                    core.device, core.device);
            throw new AssertionError("The same public key was accepted for both purposes");
        } catch (GeneralSecurityException expected) {
            check(core.events.isEmpty(), "A reused key reached Core");
        }
    }

    private static AndroidDeviceKeys.PublicKeyInfo key(KeyPairGenerator generator) {
        return new AndroidDeviceKeys.PublicKeyInfo(generator.generateKeyPair().getPublic().getEncoded(),
                AndroidDeviceKeys.SecurityLevel.SOFTWARE, false);
    }

    private static final class FakeCore {
        final AndroidDeviceKeys.PublicKeyInfo device, rules;
        final DeviceKeyGateway gateway;
        final List<String> events = new ArrayList<>(), defaults = new ArrayList<>();
        UnaryOperator<JSONObject> rulesReceipt = UnaryOperator.identity();

        FakeCore() throws GeneralSecurityException {
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            device = key(generator);
            rules = key(generator);
            String registeredKey = AppDevicePublicKey.encode(device.spki());
            gateway = new DeviceKeyGateway(true, new DeviceKeyGateway.KeyOperations() {
                @Override public byte[] ensurePublicKey() { return device.spki(); }
                @Override public byte[] sign(byte[] payload) { throw new AssertionError("Enrollment signs no results"); }
            }, (owner, token, encoded, label) -> {
                check(owner.equals(OWNER) && token.equals(TOKEN) && encoded.equals(registeredKey)
                        && "Lemma Android".equals(label), "Wrong A5 registration binding");
                events.add("app");
                return APP_DEVICE;
            });
        }

        LifeDeviceEnrollment.Enrolled enroll(String revision) throws GeneralSecurityException, IOException {
            return LifeDeviceEnrollment.enroll(gateway, OWNER, TOKEN, revision, this::register, rules, device);
        }

        JSONObject register(JSONObject arguments) throws IOException {
            try {
                String purpose = arguments.getString("p_purpose");
                check("device".equals(purpose) || "rules".equals(purpose), "Unexpected enrollment purpose");
                boolean rulesPurpose = "rules".equals(purpose);
                check(arguments.length() == 4 && APP_DEVICE.toString().equals(arguments.getString("p_device_id"))
                        && arguments.has("p_installed_defaults_revision"), "Wrong Life enrollment body");
                Object revision = arguments.get("p_installed_defaults_revision");
                if (rulesPurpose) defaults.add(arguments.getString("p_installed_defaults_revision"));
                else check(revision == JSONObject.NULL, "A defaults revision was sent for the device key");
                var key = rulesPurpose ? rules : device;
                check(arguments.getString("p_public_key").equals(AppDevicePublicKey.encode(key.spki())),
                        "Wrong public key for the enrollment purpose");
                events.add(purpose);
                var receipt = new JSONObject().put("device_id", APP_DEVICE.toString()).put("purpose", purpose)
                        .put("algorithm", "p256").put("key_id", key.keyId()).put("installed_defaults_revision", revision)
                        .put("id", (rulesPurpose ? RULES_KEY : DEVICE_KEY).toString());
                return rulesPurpose ? rulesReceipt.apply(receipt) : receipt;
            } catch (GeneralSecurityException | JSONException invalid) {
                throw new AssertionError("Invalid enrollment fixture arguments", invalid);
            }
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
