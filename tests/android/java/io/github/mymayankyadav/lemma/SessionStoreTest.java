package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.junit.Test;

public final class SessionStoreTest {
    @Test public void refreshDuringReadKeepsACompleteEncryptedVersion() throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        SecretKey key = generator.generateKey();
        Map<String, Object> before = encrypt("fixture-owner:before-refresh", key);
        Map<String, Object> after = encrypt("fixture-owner:after-refresh", key);
        AtomicReference<Map<String, Object>> current = new AtomicReference<>(before);
        AtomicBoolean refreshed = new AtomicBoolean();
        Runnable refresh = () -> {
            if (refreshed.compareAndSet(false, true)) current.set(after);
        };
        SharedPreferences preferences = preferences(current, refresh);

        // The refresh is atomically applied after the first preference read returns its value.
        // Separate iv/data reads would mix versions and fail real AES-GCM authentication here.
        assertEquals("fixture-owner:before-refresh", decrypt(SessionStore.readSealedSession(preferences), key));
        assertEquals("fixture-owner:after-refresh", decrypt(SessionStore.readSealedSession(preferences), key));
    }

    @Test public void missingOrPartialEncryptedSnapshotsRemainSignedOut() {
        for (Map<String, Object> values : java.util.List.<Map<String, Object>>of(
                Map.of(), Map.of("iv", "fixture-iv"), Map.of("data", "fixture-data"))) {
            assertNull(SessionStore.readSealedSession(preferences(new AtomicReference<>(values), () -> {})));
        }
    }

    private static Map<String, Object> encrypt(String text, SecretKey key) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        return Map.of("iv", Base64.getEncoder().encodeToString(cipher.getIV()),
            "data", Base64.getEncoder().encodeToString(cipher.doFinal(text.getBytes(StandardCharsets.UTF_8))));
    }

    private static String decrypt(SessionStore.SealedSession sealed, SecretKey key) throws Exception {
        assertNotNull(sealed);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Base64.getDecoder().decode(sealed.iv())));
        return new String(cipher.doFinal(Base64.getDecoder().decode(sealed.data())), StandardCharsets.UTF_8);
    }

    private static SharedPreferences preferences(AtomicReference<Map<String, Object>> current, Runnable afterRead) {
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
                Object value;
                if (method.getName().equals("getAll")) value = new HashMap<>(current.get());
                else if (method.getName().equals("getString")) value = current.get().getOrDefault(args[0], args[1]);
                else throw new AssertionError(method.getName());
                afterRead.run();
                return value;
            });
    }
}
