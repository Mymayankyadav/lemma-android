package io.github.mymayankyadav.lemma.mail;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class MailVault {
    static final int MAX_FIELD = 1024;
    static final Duration BODY_TTL = Duration.ofDays(7);
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int MAX_CACHE_BYTES = 3 * MailBody.MAX_TEXT_BYTES + 32;
    private static final int MAX_LOGIN_BYTES = 6 * MAX_FIELD + 16;
    private static final String AUTH = "account";
    private static final int MAX_INDEX_BYTES = 256 * 1024;
    private static final Object STORAGE_LOCK = new Object();
    private static final Map<Path, Set<Runnable>> ACCOUNT_LISTENERS = new HashMap<>();
    private static final String INDEX_PREFIX = "index-";
    private static final String BODY_PREFIX = "body-";
    private static final String TEMP_PREFIX = "sealed-";
    private final Path root;
    private final String scope;
    private final Key key;

    MailVault(Path directory, String owner, MailHost.Server endpoint, Key key) {
        scope = digest(owner + '\0' + endpoint.scope());
        root = directory.resolve(scope);
        this.key = key;
    }

    boolean hasAccount() {
        return Files.isRegularFile(root.resolve(AUTH));
    }

    static void runWhenNoAccounts(Path cache, Runnable action) throws IOException {
        synchronized (STORAGE_LOCK) {
            if (!hasAccounts(cache)) action.run();
        }
    }

    static boolean hasAccounts(Path cache) throws IOException {
        synchronized (STORAGE_LOCK) {
            if (!Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)) return false;
            try (DirectoryStream<Path> scopes = Files.newDirectoryStream(cache)) {
                for (Path scope : scopes) {
                    if (Files.isDirectory(scope, LinkOption.NOFOLLOW_LINKS)
                        && Files.isRegularFile(scope.resolve(AUTH), LinkOption.NOFOLLOW_LINKS)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    void saveAccount(MailCredential credential) throws IOException, GeneralSecurityException {
        byte[] user = credential.user.getBytes(StandardCharsets.UTF_8);
        if (user.length < 1 || user.length > MAX_FIELD * 4
            || credential.password.length < 1 || credential.password.length > MAX_FIELD) {
            throw new IOException("Invalid IMAP login");
        }
        ByteBuffer plain = ByteBuffer.allocate(4 + user.length + credential.password.length * Character.BYTES);
        boolean replaced = false;
        try {
            plain.putInt(user.length).put(user);
            for (char character : credential.password) plain.putChar(character);
            synchronized (STORAGE_LOCK) {
                write(AUTH, plain.array(), null);
                replaced = true;
                clearCachedMail();
            }
        } finally {
            Arrays.fill(plain.array(), (byte) 0);
            if (replaced) notifyAccountChanged();
        }
    }

    MailCredential readAccount() throws IOException, GeneralSecurityException {
        byte[] plain = read(AUTH, MAX_LOGIN_BYTES);
        if (plain == null) return null;
        try {
            ByteBuffer decoded = ByteBuffer.wrap(plain);
            if (decoded.remaining() < 4) throw new IOException("Invalid IMAP account");
            int length = decoded.getInt();
            int secretBytes = decoded.remaining() - length;
            if (length < 1 || length > MAX_FIELD * 4 || secretBytes <= 0
                || secretBytes > MAX_FIELD * Character.BYTES || secretBytes % Character.BYTES != 0) {
                throw new IOException("Invalid IMAP account");
            }
            byte[] user = new byte[length];
            decoded.get(user);
            char[] password = new char[secretBytes / Character.BYTES];
            for (int i = 0; i < password.length; i++) password[i] = decoded.getChar();
            return new MailCredential(new String(user, StandardCharsets.UTF_8), password);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    /** The account file's random IV changes on every atomic login replacement. */
    String accountRevision() throws IOException {
        byte[] iv = new byte[IV_BYTES];
        try (DataInputStream input = new DataInputStream(Files.newInputStream(root.resolve(AUTH)))) {
            input.readFully(iv);
        } catch (NoSuchFileException disconnected) {
            return null;
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(iv);
    }

    boolean isCurrentRevision(String revision) throws IOException {
        return revision != null && revision.equals(accountRevision());
    }

    boolean withCurrentRevision(String revision, Runnable action) throws IOException {
        synchronized (STORAGE_LOCK) {
            if (!isCurrentRevision(revision)) return false;
            action.run();
            return true;
        }
    }

    void addAccountListener(Runnable listener) {
        synchronized (STORAGE_LOCK) {
            ACCOUNT_LISTENERS.computeIfAbsent(root, path -> new HashSet<>()).add(listener);
        }
    }

    void removeAccountListener(Runnable listener) {
        synchronized (STORAGE_LOCK) {
            Set<Runnable> listeners = ACCOUNT_LISTENERS.get(root);
            if (listeners == null) return;
            listeners.remove(listener);
            if (listeners.isEmpty()) ACCOUNT_LISTENERS.remove(root);
        }
    }

    private void notifyAccountChanged() {
        List<Runnable> listeners;
        synchronized (STORAGE_LOCK) {
            listeners = new ArrayList<>(ACCOUNT_LISTENERS.getOrDefault(root, Collections.emptySet()));
        }
        listeners.forEach(Runnable::run);
    }

    MailIndexState readIndex(String revision) throws IOException, GeneralSecurityException {
        byte[] bytes = read(INDEX_PREFIX + revision, MAX_INDEX_BYTES);
        if (bytes == null) return null;
        try {
            return MailIndexState.decode(bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    boolean saveIndex(String revision, MailIndexState index) throws IOException, GeneralSecurityException {
        synchronized (STORAGE_LOCK) {
            if (!isCurrentRevision(revision)) return false;
            byte[] bytes = index.encode();
            try {
                if (bytes.length > MAX_INDEX_BYTES) throw new IOException("IMSc index cache is too large");
                write(INDEX_PREFIX + revision, bytes, null);
                return true;
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }

    MailBody readBody(String revision, MailMessage.Pointer item, Instant now)
        throws IOException, GeneralSecurityException {
        synchronized (STORAGE_LOCK) {
            if (!isCurrentRevision(revision)) return null;
            String slot = bodySlot(revision, item);
            byte[] plain = read(slot, MAX_CACHE_BYTES);
            if (plain == null) return null;
            try {
                ByteBuffer decoded = ByteBuffer.wrap(plain);
                if (decoded.remaining() < Long.BYTES + 1) throw new IOException("Invalid cached body");
                if (decoded.getLong() <= now.toEpochMilli()) {
                    Files.deleteIfExists(root.resolve(slot));
                    return null;
                }
                boolean html = decoded.get() != 0;
                return new MailBody(StandardCharsets.UTF_8.decode(decoded).toString(), html);
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }
    }

    boolean cacheBody(String revision, MailMessage.Pointer item, MailBody body, Instant now)
        throws IOException, GeneralSecurityException {
        byte[] text = body.text().getBytes(StandardCharsets.UTF_8);
        ByteBuffer plain = ByteBuffer.allocate(Long.BYTES + 1 + text.length);
        try {
            plain.putLong(now.plus(BODY_TTL).toEpochMilli()).put((byte) (body.html() ? 1 : 0)).put(text);
            if (plain.capacity() > MAX_CACHE_BYTES) throw new IOException("Body is too large to cache");
            synchronized (STORAGE_LOCK) {
                if (!isCurrentRevision(revision)) return false;
                write(bodySlot(revision, item), plain.array(), now);
                return true;
            }
        } finally {
            Arrays.fill(text, (byte) 0);
            Arrays.fill(plain.array(), (byte) 0);
        }
    }

    void purgeExpired(Instant now) throws IOException {
        synchronized (STORAGE_LOCK) {
            purgeCacheFiles(root, FileTime.from(now.minus(BODY_TTL)));
        }
    }

    /** Body timestamps are enough to prune accounts that are signed out or disconnected. */
    static void purgeExpired(Path cache, Instant now) throws IOException {
        synchronized (STORAGE_LOCK) {
            if (!Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)) return;
            FileTime oldest = FileTime.from(now.minus(BODY_TTL));
            try (DirectoryStream<Path> scopes = Files.newDirectoryStream(cache)) {
                for (Path scope : scopes) purgeCacheFiles(scope, oldest);
            }
        }
    }

    private static void purgeCacheFiles(Path directory, FileTime oldest) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        // Active writes hold STORAGE_LOCK, so any temporary files here are from interrupted writes.
        clearFiles(directory, TEMP_PREFIX);
        try (DirectoryStream<Path> bodies = Files.newDirectoryStream(directory, BODY_PREFIX + "*")) {
            for (Path entry : bodies) {
                if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                    && Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).compareTo(oldest) <= 0) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    void disconnect() throws IOException {
        boolean disconnected = false;
        try {
            synchronized (STORAGE_LOCK) {
                disconnected = Files.deleteIfExists(root.resolve(AUTH));
                clearCachedMail();
            }
        } finally {
            if (disconnected) notifyAccountChanged();
        }
    }

    private void clearCachedMail() throws IOException {
        clearFiles(root, TEMP_PREFIX);
        clearFiles(root, INDEX_PREFIX);
        clearFiles(root, BODY_PREFIX);
    }

    private static void clearFiles(Path directory, String prefix) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, prefix + "*")) {
            for (Path entry : entries) Files.deleteIfExists(entry);
        }
    }

    private void write(String slot, byte[] plain, Instant storedAt) throws IOException, GeneralSecurityException {
        Files.createDirectories(root);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key.get());
        cipher.updateAAD(aad(slot));
        byte[] iv = cipher.getIV();
        if (iv.length != IV_BYTES) throw new GeneralSecurityException("Invalid AES-GCM IV");
        byte[] encrypted = cipher.doFinal(plain);
        Path temporary = Files.createTempFile(root, TEMP_PREFIX, ".tmp");
        try {
            ByteBuffer sealed = ByteBuffer.allocate(IV_BYTES + encrypted.length).put(iv).put(encrypted);
            sealed.flip();
            try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                while (sealed.hasRemaining()) file.write(sealed);
                file.force(true);
            }
            if (storedAt != null) Files.setLastModifiedTime(temporary, FileTime.from(storedAt));
            Files.move(temporary, root.resolve(slot), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private byte[] read(String slot, int limit) throws IOException, GeneralSecurityException {
        Path file = root.resolve(slot);
        if (!Files.isRegularFile(file)) return null;
        long size = Files.size(file);
        if (size < IV_BYTES + TAG_BYTES || size > limit + IV_BYTES + TAG_BYTES) {
            throw new IOException("Invalid encrypted mail file");
        }
        byte[] sealed = Files.readAllBytes(file);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key.get(), new GCMParameterSpec(TAG_BYTES * Byte.SIZE, sealed, 0, IV_BYTES));
        cipher.updateAAD(aad(slot));
        return cipher.doFinal(sealed, IV_BYTES, sealed.length - IV_BYTES);
    }

    private byte[] aad(String slot) {
        return ("lemma-imsc-v1:" + scope + ":" + slot).getBytes(StandardCharsets.UTF_8);
    }

    private static String bodySlot(String revision, MailMessage.Pointer item) {
        return BODY_PREFIX + digest(revision + '\0' + item.key());
    }

    static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte part : hash) {
                hex.append(Character.forDigit((part & 0xff) >>> 4, 16));
                hex.append(Character.forDigit(part & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    @FunctionalInterface
    interface Key {
        SecretKey get() throws IOException, GeneralSecurityException;
    }
}
