package io.github.mymayankyadav.lemma.intake.outbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.mymayankyadav.lemma.intake.ActivityNotificationParser.Kind;
import io.github.mymayankyadav.lemma.intake.ActivityNotificationParser.Provider;
import io.github.mymayankyadav.lemma.intake.outbox.ActivityOutbox.Attempt;
import io.github.mymayankyadav.lemma.intake.outbox.ActivityOutbox.Network;
import io.github.mymayankyadav.lemma.intake.outbox.ActivityOutbox.Observation;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.junit.Before;
import org.junit.Test;

public final class ActivityOutboxTest {
    private static final UUID OWNER = new UUID(0, 1);
    private static final UUID OTHER = new UUID(0, 2);
    private static final long NOW = 1_800_000_000_000L;
    private final MemoryStore store = new MemoryStore();
    private SecretKey key;

    @Before public void createSyntheticKey() throws GeneralSecurityException {
        key = KeyGenerator.getInstance("AES").generateKey();
    }

    @Test public void encryptedRoundTripUsesOnlyTheLocalStructuredSchema() throws Exception {
        Observation item = fixture(1);
        assertTrue(open().enqueue(item));
        byte[] sealed = store.read();
        String disk = new String(sealed, StandardCharsets.UTF_8);
        assertFalse(disk.contains(item.sha256()));
        assertFalse(disk.contains(OWNER.toString()));
        assertEquals(1, open().pendingCount());

        try (DataInputStream fields = new DataInputStream(new ByteArrayInputStream(decrypt(sealed)))) {
            assertEquals(1, fields.readUnsignedByte());
            assertEquals(1, fields.readUnsignedShort());
            assertEquals(item.provider().name(), fields.readUTF());
            assertEquals(item.kind().name(), fields.readUTF());
            assertEquals(item.postedAt(), fields.readLong());
            assertEquals(item.sha256(), fields.readUTF());
            assertEquals(0, fields.readUnsignedByte());
            assertEquals(0L, fields.readLong());
            assertEquals(-1, fields.read());
        }

        assertFalse(open().enqueue(item));
        assertArrayEquals(sealed, store.read());
        assertTrue(open().enqueue(fixture(2)));
        assertFalse(Arrays.equals(Arrays.copyOf(sealed, 12), Arrays.copyOf(store.read(), 12)));
    }

    @Test public void rejectsNonDigestAndAdditionalSchemaData() throws Exception {
        assertThrows(IllegalArgumentException.class,
            () -> new Observation(Provider.ZEPTO, Kind.SHIPPED, NOW, "synthetic free text"));
        assertThrows(IllegalArgumentException.class,
            () -> new Observation(Provider.ZEPTO, Kind.SHIPPED, 0, fixture(1).sha256()));
        assertEquals(0, store.writes);

        open().enqueue(fixture(1));
        byte[] plain = decrypt(store.read());
        store.sealed = encrypt(Arrays.copyOf(plain, plain.length + 1));
        assertThrows(IOException.class, () -> open().pendingCount());
        store.sealed = encrypt(new byte[] {2, 0, 0});
        assertThrows(IOException.class, () -> open().pendingCount());
    }

    @Test public void ownerCannotOpenOrReplaceAnotherOwnersCiphertext() throws Exception {
        Observation item = fixture(1);
        open().enqueue(item);
        byte[] original = store.read();
        ActivityOutbox wrongOwner = new ActivityOutbox(OTHER, store, create -> key);

        assertThrows(IOException.class, wrongOwner::pendingCount);
        assertThrows(IOException.class, () -> wrongOwner.enqueue(fixture(2)));
        assertThrows(IOException.class, () -> wrongOwner.attempt(Network.UNMETERED, NOW, ActivityOutboxTest::unexpected));
        assertArrayEquals(original, store.read());

        MemoryStore otherStore = new MemoryStore();
        ActivityOutbox ownQueue = new ActivityOutbox(OTHER, otherStore, create -> key);
        assertTrue(ownQueue.enqueue(item));
        assertEquals(1, ownQueue.pendingCount());
        assertArrayEquals(original, store.read());
    }

    @Test public void missingKeyOrTamperingKeepsTheQueueUnreadableAndIntact() throws Exception {
        open().enqueue(fixture(1));
        byte[] original = store.read();
        ActivityOutbox missingKey = new ActivityOutbox(OWNER, store, create -> {
            assertFalse("Reading must never create a replacement key", create);
            throw new GeneralSecurityException("Synthetic missing key");
        });
        assertThrows(IOException.class, missingKey::pendingCount);
        assertThrows(IOException.class, () -> missingKey.enqueue(fixture(2)));
        assertArrayEquals(original, store.read());

        store.sealed[store.sealed.length - 1] ^= 1;
        byte[] tampered = store.read();
        assertThrows(IOException.class, () -> open().attempt(Network.UNMETERED, NOW, ActivityOutboxTest::unexpected));
        assertArrayEquals(tampered, store.read());
    }

    @Test public void unavailableAndMeteredNetworksDoNotReadOrDeliver() throws Exception {
        Observation item = fixture(1);
        open().enqueue(item);
        int reads = store.reads;
        assertEquals(Attempt.WAITING_FOR_NETWORK,
            open().attempt(Network.UNAVAILABLE, NOW, ActivityOutboxTest::unexpected));
        assertEquals(Attempt.WAITING_FOR_NETWORK,
            open().attempt(Network.METERED, NOW, ActivityOutboxTest::unexpected));
        assertEquals(reads, store.reads);

        assertEquals(Attempt.DELIVERED, open().attempt(Network.UNMETERED, NOW, received -> {
            assertEquals(item, received);
            return true;
        }));
        assertEquals(Attempt.EMPTY, open().attempt(Network.UNMETERED, NOW, ActivityOutboxTest::unexpected));
    }

    @Test public void retryTimesSurviveReopeningAndRequireUnmeteredNetwork() throws Exception {
        Observation item = fixture(1);
        open().enqueue(item);
        assertEquals(Attempt.RETRY_SCHEDULED, open().attempt(Network.UNMETERED, NOW, received -> {
            assertEquals(item, received);
            throw new IOException("Synthetic outcome unavailable");
        }));
        assertEquals(Attempt.WAITING_TO_RETRY,
            open().attempt(Network.UNMETERED, NOW + 29_999, ActivityOutboxTest::unexpected));
        assertEquals(Attempt.WAITING_FOR_NETWORK,
            open().attempt(Network.METERED, NOW + 30_000, ActivityOutboxTest::unexpected));
        assertEquals(Attempt.RETRY_SCHEDULED, open().attempt(Network.UNMETERED, NOW + 30_000, received -> {
            assertEquals(item, received);
            return false;
        }));
        assertEquals(Attempt.WAITING_TO_RETRY,
            open().attempt(Network.UNMETERED, NOW + 89_999, ActivityOutboxTest::unexpected));
        assertEquals(Attempt.DELIVERED, open().attempt(Network.UNMETERED, NOW + 90_000, received -> {
            assertEquals(item, received);
            return true;
        }));
        assertEquals(0, open().pendingCount());
    }

    @Test public void repeatedRetryDelayStopsGrowingAtFifteenMinutes() throws Exception {
        open().enqueue(fixture(1));
        long attemptAt = NOW;
        for (long delay : new long[] {30_000, 60_000, 120_000, 240_000, 480_000, 900_000, 900_000}) {
            assertEquals(Attempt.RETRY_SCHEDULED, open().attempt(Network.UNMETERED, attemptAt, item -> false));
            attemptAt += delay;
            assertEquals(Attempt.WAITING_TO_RETRY,
                open().attempt(Network.UNMETERED, attemptAt - 1, ActivityOutboxTest::unexpected));
        }
        assertEquals(Attempt.DELIVERED, open().attempt(Network.UNMETERED, attemptAt, item -> true));
    }

    @Test public void failedAcknowledgmentWriteRetainsTheSameLocalRecord() throws Exception {
        Observation item = fixture(1);
        open().enqueue(item);
        byte[] original = store.read();
        List<Observation> deliveries = new ArrayList<>();
        ActivityOutbox.Transport transport = received -> {
            deliveries.add(received);
            return true;
        };
        store.failWrites = true;
        assertThrows(IOException.class, () -> open().attempt(Network.UNMETERED, NOW, transport));
        assertArrayEquals(original, store.read());
        store.failWrites = false;
        assertEquals(Attempt.DELIVERED, open().attempt(Network.UNMETERED, NOW, transport));
        assertEquals(List.of(item, item), deliveries);
        assertEquals(0, open().pendingCount());
    }

    @Test public void anotherHandleCannotRedeliverWhileAnEnqueueCanFinish() throws Exception {
        Observation first = fixture(1);
        Observation second = fixture(2);
        open().enqueue(first);
        assertEquals(Attempt.DELIVERED, open().attempt(Network.UNMETERED, NOW, received -> {
            assertEquals(first, received);
            assertEquals(Attempt.IN_PROGRESS,
                open().attempt(Network.UNMETERED, NOW, ActivityOutboxTest::unexpected));
            assertTrue(open().enqueue(second));
            return true;
        }));
        assertEquals(1, open().pendingCount());
        assertEquals(Attempt.DELIVERED, open().attempt(Network.UNMETERED, NOW, received -> {
            assertEquals(second, received);
            return true;
        }));
    }

    @Test public void fullQueueRejectsNewRecordsWithoutDroppingTheHead() throws Exception {
        ActivityOutbox queue = open();
        for (int i = 0; i < ActivityOutbox.CAPACITY; i++) assertTrue(queue.enqueue(fixture(i)));
        assertThrows(IOException.class, () -> queue.enqueue(fixture(ActivityOutbox.CAPACITY)));
        assertEquals(ActivityOutbox.CAPACITY, queue.pendingCount());
        assertEquals(Attempt.DELIVERED, queue.attempt(Network.UNMETERED, NOW, received -> {
            assertEquals(fixture(0), received);
            return true;
        }));
    }

    private ActivityOutbox open() {
        return new ActivityOutbox(OWNER, store, create -> key);
    }

    private static Observation fixture(int number) throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(("synthetic fixture " + number).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte value : hash) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return new Observation(Provider.AMAZON, Kind.SHIPPED, NOW, hex.toString());
        } catch (GeneralSecurityException unavailable) {
            throw new IOException(unavailable);
        }
    }

    private byte[] decrypt(byte[] sealed) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, sealed, 0, 12));
        cipher.updateAAD(("lemma.activity.outbox.v1:" + OWNER).getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(sealed, 12, sealed.length - 12);
    }

    private byte[] encrypt(byte[] plain) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(("lemma.activity.outbox.v1:" + OWNER).getBytes(StandardCharsets.UTF_8));
        byte[] iv = cipher.getIV();
        byte[] data = cipher.doFinal(plain);
        byte[] sealed = Arrays.copyOf(iv, iv.length + data.length);
        System.arraycopy(data, 0, sealed, iv.length, data.length);
        return sealed;
    }

    private static boolean unexpected(Observation observation) {
        throw new AssertionError("The fake transport was ineligible");
    }

    private static final class MemoryStore implements ActivityOutbox.Store {
        byte[] sealed;
        int reads;
        int writes;
        boolean failWrites;

        @Override public byte[] read() {
            reads++;
            return sealed == null ? null : sealed.clone();
        }

        @Override public void replace(byte[] value) throws IOException {
            if (failWrites) throw new IOException("Synthetic write failure");
            sealed = value.clone();
            writes++;
        }
    }
}
