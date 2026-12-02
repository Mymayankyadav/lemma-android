package io.github.mymayankyadav.lemma.intake.outbox;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.system.ErrnoException;
import android.system.Os;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.UUID;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/** Android storage adapter for local A10 use. The future caller must establish the current owner. */
final class AndroidActivityOutbox {
    private static final String KEY_ALIAS = "lemma.activity.outbox.v1";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private AndroidActivityOutbox() {}

    static ActivityOutbox open(Context context, UUID owner) throws GeneralSecurityException {
        File directory = new File(context.getNoBackupFilesDir(), "activity-outbox");
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(owner.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder name = new StringBuilder(hash.length * 2);
        for (byte value : hash) {
            name.append(HEX[(value & 0xff) >>> 4]).append(HEX[value & 15]);
        }
        return new ActivityOutbox(owner, new FileStore(new File(directory, name + ".sealed")),
            AndroidActivityOutbox::key);
    }

    private static SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        Key saved = store.getKey(KEY_ALIAS, null);
        if (saved instanceof SecretKey secret) return secret;
        if (saved != null || !create) throw new GeneralSecurityException("Activity outbox key unavailable");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return generator.generateKey();
    }

    private record FileStore(File file) implements ActivityOutbox.Store {
        @Override public byte[] read() throws IOException {
            FileInputStream input;
            try {
                input = new FileInputStream(file);
            } catch (FileNotFoundException missing) {
                if (!file.exists()) return null;
                throw missing;
            }
            try (DataInputStream data = new DataInputStream(input)) {
                long size = input.getChannel().size();
                if (size <= 0 || size > ActivityOutbox.MAX_SEALED_BYTES) {
                    throw new IOException("Invalid activity outbox file size");
                }
                byte[] sealed = new byte[(int) size];
                data.readFully(sealed);
                if (data.read() != -1) throw new IOException("Unexpected activity outbox file data");
                return sealed;
            }
        }

        @Override public void replace(byte[] sealed) throws IOException {
            File directory = file.getParentFile();
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("Activity outbox directory unavailable");
            }
            // A fixed staging path is reused after an interrupted write. The outbox serializes file access.
            File temporary = new File(directory, file.getName() + ".new");
            try {
                try (FileOutputStream output = new FileOutputStream(temporary)) {
                    output.write(sealed);
                    output.getFD().sync();
                }
                Os.rename(temporary.getPath(), file.getPath());
            } catch (ErrnoException failed) {
                throw new IOException("Activity outbox replacement failed", failed);
            } finally {
                temporary.delete();
            }
        }
    }
}
