package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Seals one owner/phone's state and anchors its latest committed generation in Keystore. */
final class SealedSiteGrantFile {
    static final int MAX_PLAINTEXT_BYTES = 4 * 1024 * 1024;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final Object PROCESS_LOCK = new Object();
    private static final String DOMAIN = "org.lemma.android/site-grant-store/v1";

    @FunctionalInterface
    interface OpenKeys {
        KeyRing open() throws IOException, GeneralSecurityException;
    }

    interface KeyRing {
        Iterable<String> aliases() throws GeneralSecurityException;
        SecretKey get(String alias) throws GeneralSecurityException;
        SecretKey create(String alias) throws GeneralSecurityException;
        void delete(String alias) throws GeneralSecurityException;
    }

    @FunctionalInterface
    interface Operation<T> {
        T run(Transaction transaction) throws IOException, GeneralSecurityException;
    }

    private final Path directory;
    private final String associatedData;
    private final String encryptionAlias;
    private final String commitPrefix;
    private final OpenKeys openKeys;

    private record Commit(long generation, String digest) {}

    SealedSiteGrantFile(Path noBackup, String owner, String phone, OpenKeys openKeys) {
        associatedData = DOMAIN + "\n" + owner + "\n" + phone + "\n";
        String binding = fingerprint(associatedData.getBytes(StandardCharsets.US_ASCII));
        directory = noBackup.resolve("lemma.a20." + binding);
        encryptionAlias = "lemma.a20.v1." + binding + ".aes";
        commitPrefix = "lemma.a20.v1." + binding + ".commit.";
        this.openKeys = openKeys;
    }

    <T> T access(Operation<T> operation) {
        synchronized (PROCESS_LOCK) {
            try {
                Files.createDirectories(directory);
                try (var channel = FileChannel.open(directory.resolve("lock"), StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE);
                        var ignored = channel.lock()) {
                    KeyRing keys = openKeys.open();
                    Commit current = null;
                    for (String alias : keys.aliases()) {
                        if (!alias.startsWith(commitPrefix)) continue;
                        Commit marker = commit(alias);
                        if (current != null && current.generation == marker.generation) {
                            throw new GeneralSecurityException("Conflicting site-grant commit markers");
                        }
                        if (current == null || current.generation < marker.generation) current = marker;
                    }
                    return operation.run(new Transaction(keys, current));
                }
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                throw new IllegalStateException("Site-grant storage is unavailable", e);
            }
        }
    }

    final class Transaction {
        private final KeyRing keys;
        private final Commit current;

        private Transaction(KeyRing keys, Commit current) {
            this.keys = keys;
            this.current = current;
        }

        byte[] read() throws IOException, GeneralSecurityException {
            if (current == null) return null;
            Path file = stateFile(current.generation);
            long length = Files.size(file);
            if (length < NONCE_BYTES + TAG_BYTES || length > MAX_PLAINTEXT_BYTES + NONCE_BYTES + TAG_BYTES) {
                throw new IOException("Invalid sealed state length");
            }
            byte[] sealed = new byte[(int) length];
            try (var input = new DataInputStream(Files.newInputStream(file))) {
                input.readFully(sealed);
                if (input.read() != -1) throw new IOException("Unexpected sealed state data");
            }
            if (!current.digest.equals(fingerprint(sealed))) {
                throw new GeneralSecurityException("Sealed state does not match its commit marker");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey(false), new GCMParameterSpec(TAG_BYTES * Byte.SIZE,
                    sealed, 0, NONCE_BYTES));
            cipher.updateAAD(aad(current.generation));
            return cipher.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES);
        }

        void replace(byte[] contents) throws IOException, GeneralSecurityException {
            if (contents.length > MAX_PLAINTEXT_BYTES) throw new IOException("Site-grant storage is full");
            long next = current == null ? 1 : Math.addExact(current.generation, 1);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(current == null));
            cipher.updateAAD(aad(next));
            byte[] nonce = cipher.getIV();
            if (nonce.length != NONCE_BYTES) throw new GeneralSecurityException("Unexpected AES-GCM nonce length");
            byte[] ciphertext = cipher.doFinal(contents);
            byte[] sealed = ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
            Path temporary = Files.createTempFile(directory, "write-", ".pending");
            try {
                try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                    ByteBuffer bytes = ByteBuffer.wrap(sealed);
                    while (bytes.hasRemaining()) channel.write(bytes);
                    channel.force(true);
                }
                Files.move(temporary, stateFile(next), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                    channel.force(true);
                }
                // A crash before this marker leaves the previous state selected. Afterwards only this generation can load.
                markCommitted(keys, commitPrefix + next + "." + fingerprint(sealed));
                removeSuperseded(keys, next);
            } finally {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException | RuntimeException ignored) {
                    // A failed attempt may leave an uncommitted, encrypted temporary file.
                }
            }
        }

        private SecretKey encryptionKey(boolean create) throws GeneralSecurityException {
            SecretKey key = keys.get(encryptionAlias);
            if (key != null) return key;
            if (create) return keys.create(encryptionAlias);
            throw new GeneralSecurityException("Site-grant encryption key is missing");
        }
    }

    private static void markCommitted(KeyRing keys, String alias) throws GeneralSecurityException {
        try {
            keys.create(alias);
        } catch (GeneralSecurityException | RuntimeException failed) {
            // Keystore can finish generation before the caller receives its reply.
            try {
                if (keys.get(alias) != null) return;
            } catch (GeneralSecurityException | RuntimeException unavailable) {
                failed.addSuppressed(unavailable);
            }
            throw failed;
        }
    }

    private void removeSuperseded(KeyRing keys, long current) {
        try {
            for (String alias : keys.aliases()) {
                if (!alias.startsWith(commitPrefix)) continue;
                long generation = commit(alias).generation;
                if (generation < current) {
                    // Delete the old marker first so even an interrupted cleanup cannot select the old file.
                    keys.delete(alias);
                    Files.deleteIfExists(stateFile(generation));
                }
            }
        } catch (IOException | GeneralSecurityException | RuntimeException ignored) {
            // The greatest committed marker still selects the new file.
        }
    }

    private Commit commit(String alias) throws GeneralSecurityException {
        int separator = alias.indexOf('.', commitPrefix.length());
        if (separator < 0) throw new GeneralSecurityException("Invalid site-grant commit marker");
        String sequence = alias.substring(commitPrefix.length(), separator);
        String digest = alias.substring(separator + 1);
        try {
            long value = Long.parseLong(sequence);
            if (value > 0 && sequence.equals(Long.toString(value)) && digest.matches("[A-Za-z0-9_-]{43}")) {
                return new Commit(value, digest);
            }
        } catch (NumberFormatException ignored) {
            // Reject malformed aliases in this store's namespace.
        }
        throw new GeneralSecurityException("Invalid site-grant commit marker");
    }

    private Path stateFile(long generation) {
        return directory.resolve("state-" + generation);
    }

    private byte[] aad(long generation) {
        return (associatedData + generation + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static String fingerprint(byte[] input) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(input);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
