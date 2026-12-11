package io.github.mymayankyadav.lemma;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import io.github.mymayankyadav.lemma.lifedata.PhoneDataProvider;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/**
 * N123 · N2 the copy of the signed-in session that lock-screen actions use: the Supabase URL, the publishable key and
 * the current access token (about an hour), encrypted with an AES-GCM key that never leaves the Android Keystore.
 * Cleared on sign-out. The refresh token stays in the web layer only (see auth.ts).
 */
public final class SessionStore {
    private static final String PREFS = "lemma.session";
    private static final String KEY_ALIAS = "lemma.session.v1";
    private static volatile long version;

    /** Memory-only fence for live phone authority. An odd version means the stored session is changing. */
    public static long version() { return version; }

    private static synchronized void applySession(SharedPreferences.Editor edit) {
        version++;
        try {
            edit.apply();
        } finally {
            version++;
        }
    }

    public static final class Session {
        public final String url, key, accessToken, ownerId, device;
        public final long expiresAt;
        public Session(String url, String key, String accessToken, long expiresAt) {
            this(url,key,accessToken,expiresAt,"","");
        }
        public Session(String url,String key,String accessToken,long expiresAt,String ownerId,String device) {
            this.url = url; this.key = key; this.accessToken = accessToken; this.expiresAt = expiresAt; this.ownerId=ownerId;this.device=device;
        }

        String authSessionId() {
            try {
                String payload=accessToken.split("\\.")[1];
                JSONObject claims=new JSONObject(new String(Base64.decode(payload,Base64.URL_SAFE),StandardCharsets.UTF_8));
                return ownerId.equals(claims.optString("sub")) ? claims.optString("session_id", "") : "";
            } catch(Exception unreadable) { return ""; }
        }
    }

    private SessionStore() {}

    private static SecretKey secret() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(KEY_ALIAS)) return ((KeyStore.SecretKeyEntry) store.getEntry(KEY_ALIAS, null)).getSecretKey();
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return generator.generateKey();
    }

    public static void save(Context context, Session session) {
        try {
            String plain = new JSONObject().put("url", session.url).put("key", session.key)
                .put("device",session.device).put("ownerId",session.ownerId).put("accessToken", session.accessToken).put("expiresAt", session.expiresAt).toString();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secret());
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            applySession(prefs(context).edit()
                .putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString("data", Base64.encodeToString(sealed, Base64.NO_WRAP)));
            notifyPhoneData(context);
        } catch (Exception e) {
            clear(context);
        }
    }

    public static Session load(Context context) {
        SealedSession sealed = readSealedSession(prefs(context));
        if (sealed == null) return null;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, secret(), new GCMParameterSpec(128, Base64.decode(sealed.iv(), Base64.NO_WRAP)));
            JSONObject json = new JSONObject(new String(cipher.doFinal(Base64.decode(sealed.data(), Base64.NO_WRAP)), StandardCharsets.UTF_8));
            String owner=json.optString("ownerId","");
            if(owner.isEmpty())try{
                String payload=json.getString("accessToken").split("\\.")[1];
                owner=new JSONObject(new String(Base64.decode(payload,Base64.URL_SAFE),StandardCharsets.UTF_8)).optString("sub","");
            }catch(Exception legacyToken){/* An unidentified queue stays retained, never assigned to another account. */}
            return new Session(json.getString("url"), json.getString("key"), json.getString("accessToken"), json.getLong("expiresAt"),owner,json.optString("device",""));
        } catch (Exception e) {
            return null;
        }
    }

    record SealedSession(String iv, String data) {}

    static SealedSession readSealedSession(SharedPreferences preferences) {
        // A token refresh applies these two fields together. Read one coherent version so a mixed
        // GCM pair cannot masquerade as sign-out and purge the phone-data queues.
        java.util.Map<String, ?> snapshot = preferences.getAll();
        Object iv = snapshot.get("iv"), data = snapshot.get("data");
        return iv instanceof String && data instanceof String ? new SealedSession((String) iv, (String) data) : null;
    }

    public static void clear(Context context) {
        applySession(prefs(context).edit().clear());
        notifyPhoneData(context);
    }

    private static void notifyPhoneData(Context context) {
        // A scheduling failure must not clear an otherwise valid encrypted app session.
        try {
            if (context.getApplicationContext() instanceof PhoneDataProvider provider) {
                provider.phoneDataSessionChanged();
            }
        } catch (RuntimeException unavailable) {
            // The periodic jobs remain registered and will re-check the current session later.
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
