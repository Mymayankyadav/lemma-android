package io.github.mymayankyadav.lemma.browser.siteaccess;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.Key;
import java.security.KeyStore;
import java.util.Collections;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/** Supplies installation-local, non-exportable Android keys for the no-backup grant store. */
public final class AndroidSiteGrantStore {
    private static final String PROVIDER = "AndroidKeyStore";

    private AndroidSiteGrantStore() {}

    public static SiteGrantStore open(Context context, SiteGrantStore.Enrollment enrollment, AndroidSiteAccessAudit journal) {
        if (!journal.belongsTo(context, enrollment.ownerId(), enrollment.phoneId())) {
            throw new IllegalArgumentException("The site-grant journal belongs to another enrollment");
        }
        var directory = context.getApplicationContext().getNoBackupFilesDir().toPath();
        return new SiteGrantStore(enrollment,
                new SealedSiteGrantFile(directory, enrollment.ownerId(), enrollment.phoneId(), AndroidKeys::open),
                journal::grantRow);
    }

    private record AndroidKeys(KeyStore store) implements SealedSiteGrantFile.KeyRing {
        static AndroidKeys open() throws IOException, GeneralSecurityException {
            var store = KeyStore.getInstance(PROVIDER);
            store.load(null);
            return new AndroidKeys(store);
        }

        @Override public Iterable<String> aliases() throws GeneralSecurityException {
            return Collections.list(store.aliases());
        }

        @Override public SecretKey get(String alias) throws GeneralSecurityException {
            Key value = store.getKey(alias, null);
            return value == null ? null : checked(value);
        }

        @Override public SecretKey create(String alias) throws GeneralSecurityException {
            if (store.containsAlias(alias)) throw new InvalidKeyException("Site-grant alias already exists");
            var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
            generator.init(new KeyGenParameterSpec.Builder(alias,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build());
            return checked(generator.generateKey());
        }

        @Override public void delete(String alias) throws GeneralSecurityException {
            store.deleteEntry(alias);
        }

        private static SecretKey checked(Key value) throws InvalidKeyException {
            if (!(value instanceof SecretKey key) || !KeyProperties.KEY_ALGORITHM_AES.equals(key.getAlgorithm())
                    || key.getEncoded() != null || key.getFormat() != null) {
                throw new InvalidKeyException("Expected a non-exportable Android AES key");
            }
            return key;
        }
    }
}
