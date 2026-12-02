package io.github.mymayankyadav.lemma.intake.outbox;

import io.github.mymayankyadav.lemma.intake.ActivityNotificationParser.Kind;
import io.github.mymayankyadav.lemma.intake.ActivityNotificationParser.Provider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Local, single-process FIFO. Storage receives authenticated ciphertext only. */
final class ActivityOutbox {
    static final int CAPACITY = 100;
    static final int MAX_SEALED_BYTES = 16 * 1024;
    private static final int VERSION = 1;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_RETRY_LEVEL = 6;
    private static final long FIRST_DELAY_MS = 30_000;
    private static final long MAX_DELAY_MS = 15 * 60_000;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Object LOCK = new Object();
    private static final Set<UUID> IN_FLIGHT = new HashSet<>();

    record Observation(Provider provider, Kind kind, long postedAt, String sha256) {
        Observation {
            Objects.requireNonNull(provider);
            Objects.requireNonNull(kind);
            if (postedAt <= 0 || sha256 == null || !SHA256.matcher(sha256).matches()) {
                throw new IllegalArgumentException("Invalid activity observation");
            }
        }
    }

    enum Network { UNAVAILABLE, METERED, UNMETERED }
    enum Attempt { WAITING_FOR_NETWORK, EMPTY, WAITING_TO_RETRY, IN_PROGRESS, DELIVERED, RETRY_SCHEDULED }

    interface Store {
        /** A null value means this owner has no stored state. */
        byte[] read() throws IOException;
        void replace(byte[] sealed) throws IOException;
    }

    interface KeySource {
        SecretKey get(boolean create) throws GeneralSecurityException, IOException;
    }

    @FunctionalInterface
    interface Transport {
        /** An injected delivery simulation. True acknowledges this observation. */
        boolean deliver(Observation observation) throws IOException;
    }

    private record Pending(Observation observation, int retryLevel, long retryAt) {
        Pending {
            if (retryLevel < 0 || retryLevel > MAX_RETRY_LEVEL || retryAt < 0
                || (retryLevel == 0) != (retryAt == 0)) {
                throw new IllegalArgumentException("Invalid activity retry state");
            }
        }

        Pending retry(long now) {
            int level = Math.min(retryLevel + 1, MAX_RETRY_LEVEL);
            long delay = Math.min(FIRST_DELAY_MS << (level - 1), MAX_DELAY_MS);
            return new Pending(observation, level, Math.min(now, Long.MAX_VALUE - delay) + delay);
        }
    }

    private final UUID owner;
    private final byte[] ownerTag;
    private final Store store;
    private final KeySource keys;

    ActivityOutbox(UUID owner, Store store, KeySource keys) {
        this.owner = Objects.requireNonNull(owner);
        this.ownerTag = ("lemma.activity.outbox.v1:" + owner).getBytes(StandardCharsets.UTF_8);
        this.store = Objects.requireNonNull(store);
        this.keys = Objects.requireNonNull(keys);
    }

    /** Returns false for a digest already waiting in this owner's queue. */
    boolean enqueue(Observation observation) throws IOException {
        Objects.requireNonNull(observation);
        synchronized (LOCK) {
            List<Pending> rows = load();
            for (Pending row : rows) {
                if (row.observation().sha256().equals(observation.sha256())) return false;
            }
            if (rows.size() >= CAPACITY) throw new IOException("Activity outbox is full");
            rows.add(new Pending(observation, 0, 0));
            save(rows);
            return true;
        }
    }

    int pendingCount() throws IOException {
        synchronized (LOCK) {
            return load().size();
        }
    }

    /** Tries the first due observation under the caller's synthetic network state. */
    Attempt attempt(Network network, long now, Transport transport) throws IOException {
        if (network != Network.UNMETERED) return Attempt.WAITING_FOR_NETWORK;
        if (now < 0) throw new IllegalArgumentException("Invalid activity retry time");
        Objects.requireNonNull(transport);
        Pending first;
        synchronized (LOCK) {
            if (IN_FLIGHT.contains(owner)) return Attempt.IN_PROGRESS;
            List<Pending> rows = load();
            if (rows.isEmpty()) return Attempt.EMPTY;
            first = rows.get(0);
            if (first.retryAt() > now) return Attempt.WAITING_TO_RETRY;
            IN_FLIGHT.add(owner);
        }

        try {
            boolean acknowledged;
            try {
                acknowledged = transport.deliver(first.observation());
            } catch (IOException unavailable) {
                acknowledged = false;
            }
            synchronized (LOCK) {
                // Enqueues can finish during delivery. Reload before removing or rescheduling the head.
                List<Pending> rows = load();
                if (rows.isEmpty() || !first.equals(rows.get(0))) {
                    throw new IOException("Activity outbox changed during delivery");
                }
                if (acknowledged) rows.remove(0);
                else rows.set(0, first.retry(now));
                save(rows);
            }
            return acknowledged ? Attempt.DELIVERED : Attempt.RETRY_SCHEDULED;
        } finally {
            synchronized (LOCK) {
                IN_FLIGHT.remove(owner);
            }
        }
    }

    private List<Pending> load() throws IOException {
        byte[] sealed = store.read();
        if (sealed == null) return new ArrayList<>();
        if (sealed.length < IV_BYTES + TAG_BITS / Byte.SIZE || sealed.length > MAX_SEALED_BYTES) {
            throw new IOException("Invalid activity outbox size");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keys.get(false), new GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES));
            cipher.updateAAD(ownerTag);
            return decode(cipher.doFinal(sealed, IV_BYTES, sealed.length - IV_BYTES));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new IOException("Activity outbox cannot be read", invalid);
        }
    }

    private void save(List<Pending> rows) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(true));
            cipher.updateAAD(ownerTag);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != IV_BYTES) throw new IOException("Invalid activity outbox IV");
            byte[] data = cipher.doFinal(encode(rows));
            byte[] sealed = new byte[iv.length + data.length];
            System.arraycopy(iv, 0, sealed, 0, iv.length);
            System.arraycopy(data, 0, sealed, iv.length, data.length);
            store.replace(sealed);
        } catch (GeneralSecurityException unavailable) {
            throw new IOException("Activity outbox cannot be encrypted", unavailable);
        }
    }

    private static byte[] encode(List<Pending> rows) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream data = new DataOutputStream(bytes)) {
            data.writeByte(VERSION);
            data.writeShort(rows.size());
            for (Pending row : rows) {
                Observation item = row.observation();
                data.writeUTF(item.provider().name());
                data.writeUTF(item.kind().name());
                data.writeLong(item.postedAt());
                data.writeUTF(item.sha256());
                data.writeByte(row.retryLevel());
                data.writeLong(row.retryAt());
            }
        }
        return bytes.toByteArray();
    }

    private static List<Pending> decode(byte[] plain) throws IOException {
        try (DataInputStream data = new DataInputStream(new ByteArrayInputStream(plain))) {
            if (data.readUnsignedByte() != VERSION) throw new IOException("Unknown activity outbox version");
            int count = data.readUnsignedShort();
            if (count > CAPACITY) throw new IOException("Invalid activity outbox count");
            List<Pending> rows = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                Observation item = new Observation(Provider.valueOf(data.readUTF()), Kind.valueOf(data.readUTF()),
                    data.readLong(), data.readUTF());
                rows.add(new Pending(item, data.readUnsignedByte(), data.readLong()));
            }
            if (data.read() != -1) throw new IOException("Unexpected activity outbox data");
            return rows;
        }
    }
}
