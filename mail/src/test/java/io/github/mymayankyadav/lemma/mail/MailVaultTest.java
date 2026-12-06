package io.github.mymayankyadav.lemma.mail;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class MailVaultTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();
    private static final MailHost.Server ENDPOINT = new MailHost.Server("localhost", 993, false);
    private static final MailMessage.Pointer POINTER = new MailMessage.Pointer("test-account", 567, 90);
    private static final Instant NOW = Instant.parse("2026-12-05T08:00:00Z");

    @Test public void accountIsOffUntilSavedAndCiphertextIsOwnerAndEndpointBound() throws Exception {
        Path root = files.newFolder().toPath();
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        MailVault a = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        MailVault b = new MailVault(root, "owner-b", ENDPOINT, () -> key);
        MailVault otherEndpoint = new MailVault(root, "owner-a", new MailHost.Server("localhost", 143, true),
            () -> key);
        assertFalse(a.hasAccount());
        assertNull(a.readAccount());
        char[] entered = "test-mail-secret".toCharArray();
        try (MailCredential credential = new MailCredential("synthetic-user", entered)) {
            a.saveAccount(credential);
        }
        assertArrayEquals(new char[entered.length], entered);
        assertTrue(a.hasAccount());
        assertNull(b.readAccount());
        assertNull(otherEndpoint.readAccount());
        try (MailCredential restored = a.readAccount()) {
            assertEquals("synthetic-user", restored.user);
            assertArrayEquals("test-mail-secret".toCharArray(), restored.password);
        }

        Path account = root.resolve(MailVault.digest("owner-a\0" + ENDPOINT.scope())).resolve("account");
        byte[] sealed = Files.readAllBytes(account);
        assertFalse(new String(sealed, StandardCharsets.ISO_8859_1).contains("synthetic-user"));
        assertFalse(new String(sealed, StandardCharsets.UTF_16BE).contains("test-mail-secret"));

        Path other = root.resolve(MailVault.digest("owner-b\0" + ENDPOINT.scope())).resolve("account");
        Files.createDirectories(other.getParent());
        Files.copy(account, other);
        assertThrows(GeneralSecurityException.class, b::readAccount);
        sealed[sealed.length - 1] ^= 1;
        Files.write(account, sealed);
        assertThrows(GeneralSecurityException.class, a::readAccount);
    }

    @Test public void aFailedReplacementKeepsTheWorkingAccount() throws Exception {
        Path root = files.newFolder().toPath();
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        MailVault original = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        try (MailCredential credential = new MailCredential("working", "old-test-value".toCharArray())) {
            original.saveAccount(credential);
        }
        MailVault unavailable = new MailVault(root, "owner-a", ENDPOINT, () -> {
            throw new GeneralSecurityException("Simulated key failure");
        });
        try (MailCredential changed = new MailCredential("replacement", "new-test-value".toCharArray())) {
            assertThrows(GeneralSecurityException.class, () -> unavailable.saveAccount(changed));
        }
        try (MailCredential restored = original.readAccount()) {
            assertEquals("working", restored.user);
            assertArrayEquals("old-test-value".toCharArray(), restored.password);
        }
    }

    @Test public void bodyCacheEncryptsAndExpiresAtSevenDaysAndDisconnectClearsIt() throws Exception {
        Path root = files.newFolder().toPath();
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        MailVault vault = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        String revision = saveLogin(vault, "first-fixture-value");
        assertNull(vault.readBody(revision, POINTER, NOW));
        MailBody body = new MailBody("fixture mail body", false);
        assertTrue(vault.cacheBody(revision, POINTER, body, NOW));
        assertEquals(body, vault.readBody(revision, POINTER, NOW.plus(MailVault.BODY_TTL).minusMillis(1)));
        try (var paths = Files.walk(root)) {
            Path stored = paths.filter(p -> p.getFileName().toString().startsWith("body-"))
                .findFirst().orElseThrow();
            assertFalse(new String(Files.readAllBytes(stored), StandardCharsets.UTF_8).contains(body.text()));
        }
        assertNull(vault.readBody(revision, POINTER, NOW.plus(MailVault.BODY_TTL)));
        assertTrue(vault.cacheBody(revision, POINTER, body, NOW));
        vault.purgeExpired(NOW.plus(MailVault.BODY_TTL));
        assertNull(vault.readBody(revision, POINTER, NOW));
        assertTrue(vault.cacheBody(revision, POINTER, body, NOW));
        vault.disconnect();
        assertNull(vault.readBody(revision, POINTER, NOW));
        assertFalse(vault.hasAccount());
    }

    @Test public void offlineMaintenanceDeletesExpiredBodiesAcrossAccounts() throws Exception {
        Path root = files.newFolder().toPath();
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        MailVault signedOut = new MailVault(root, "previous-owner", ENDPOINT, () -> key);
        MailVault current = new MailVault(root, "current-owner",
            new MailHost.Server("localhost", 143, true), () -> key);
        MailBody body = new MailBody("synthetic body", false);
        String previousRevision = saveLogin(signedOut, "previous-fixture-value");
        String currentRevision = saveLogin(current, "current-fixture-value");
        assertTrue(signedOut.cacheBody(previousRevision, POINTER, body, NOW));
        Path expiredFile;
        try (var paths = Files.walk(root)) {
            expiredFile = paths.filter(p -> p.getFileName().toString().startsWith("body-"))
                .findFirst().orElseThrow();
        }
        Instant expiry = NOW.plus(MailVault.BODY_TTL);
        assertTrue(current.cacheBody(currentRevision, POINTER, body, expiry.minusSeconds(1)));

        MailVault.purgeExpired(root, expiry);

        assertFalse(Files.exists(expiredFile));
        assertTrue(signedOut.hasAccount());
        assertEquals(body, current.readBody(currentRevision, POINTER, expiry));
    }

    @Test public void maintenanceAndLoginChangesRemoveAbandonedEncryptedWrites() throws Exception {
        Path root = files.newFolder().toPath();
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        MailVault vault = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        String revision = saveLogin(vault, "first-fixture-value");
        MailBody body = new MailBody("fixture body", false);
        assertTrue(vault.cacheBody(revision, POINTER, body, NOW));

        Path stored;
        try (var paths = Files.walk(root)) {
            stored = paths.filter(path -> path.getFileName().toString().startsWith("body-"))
                .findFirst().orElseThrow();
        }
        byte[] sealed = Files.readAllBytes(stored);
        Path interrupted = stored.resolveSibling("sealed-interrupted.tmp");
        Files.write(interrupted, sealed);

        MailVault.purgeExpired(root, NOW);

        assertFalse(Files.exists(interrupted));
        assertEquals(body, vault.readBody(revision, POINTER, NOW));

        Files.write(interrupted, sealed);
        saveLogin(vault, "second-fixture-value");
        assertFalse(Files.exists(interrupted));

        Files.write(interrupted, sealed);
        vault.disconnect();
        assertFalse(Files.exists(interrupted));
    }

    @Test public void disconnectRemovesTheSyncScheduleOnlyAfterTheLastLogin() throws Exception {
        Path root = files.newFolder().toPath();
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        MailVault first = new MailVault(root, "first-owner", ENDPOINT, () -> key);
        MailVault second = new MailVault(root, "second-owner", ENDPOINT, () -> key);
        saveLogin(first, "first-fixture-value");
        saveLogin(second, "second-fixture-value");
        AtomicInteger cancellations = new AtomicInteger();

        second.disconnect();
        MailVault.runWhenNoAccounts(root, cancellations::incrementAndGet);
        assertFalse(second.hasAccount());
        assertTrue(first.hasAccount());
        assertTrue(MailVault.hasAccounts(root));
        assertEquals(0, cancellations.get());

        first.disconnect();
        MailVault.runWhenNoAccounts(root, cancellations::incrementAndGet);
        assertFalse(MailVault.hasAccounts(root));
        assertEquals(1, cancellations.get());
    }

    @Test public void replacedOrDisconnectedLoginCannotPublishAnInflightBody() throws Exception {
        Path root = files.newFolder().toPath();
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        MailVault viewer = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        MailVault settings = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        String previous = saveLogin(settings, "first-fixture-value");
        MailBody staleBody = new MailBody("old body", false);
        MailBody currentBody = new MailBody("new body", false);
        assertTrue(viewer.cacheBody(previous, POINTER, staleBody, NOW));

        String replacement = saveLogin(settings, "second-fixture-value");
        AtomicInteger displayed = new AtomicInteger();
        assertFalse(viewer.cacheBody(previous, POINTER, staleBody, NOW));
        assertFalse(viewer.withCurrentRevision(previous, displayed::incrementAndGet));
        assertNull(viewer.readBody(replacement, POINTER, NOW));
        assertTrue(viewer.cacheBody(replacement, POINTER, currentBody, NOW));
        assertEquals(currentBody, viewer.readBody(replacement, POINTER, NOW));
        assertTrue(viewer.withCurrentRevision(replacement, displayed::incrementAndGet));

        settings.disconnect();
        assertFalse(viewer.cacheBody(replacement, POINTER, currentBody, NOW));
        assertFalse(viewer.withCurrentRevision(replacement, displayed::incrementAndGet));
        assertNull(viewer.readBody(replacement, POINTER, NOW));
        assertEquals(1, displayed.get());
        try (var paths = Files.walk(root)) {
            assertFalse(paths.anyMatch(p -> p.getFileName().toString().startsWith("body-")));
        }
    }

    @Test public void loginChangesNotifyOpenViewsInTheSameAccount() throws Exception {
        Path root = files.newFolder().toPath();
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        MailVault settings = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        MailVault inbox = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        MailVault body = new MailVault(root, "owner-a", ENDPOINT, () -> key);
        MailVault other = new MailVault(root, "owner-b", ENDPOINT, () -> key);
        saveLogin(settings, "first-fixture-value");

        AtomicInteger inboxUpdates = new AtomicInteger();
        AtomicInteger bodyUpdates = new AtomicInteger();
        Runnable refreshInbox = inboxUpdates::incrementAndGet;
        Runnable refreshBody = bodyUpdates::incrementAndGet;
        inbox.addAccountListener(refreshInbox);
        body.addAccountListener(refreshBody);
        try {
            saveLogin(other, "unrelated-fixture-value");
            assertEquals(0, inboxUpdates.get());
            assertEquals(0, bodyUpdates.get());

            saveLogin(settings, "second-fixture-value");
            assertEquals(1, inboxUpdates.get());
            assertEquals(1, bodyUpdates.get());

            body.removeAccountListener(refreshBody);
            settings.disconnect();
            assertEquals(2, inboxUpdates.get());
            assertEquals(1, bodyUpdates.get());
        } finally {
            inbox.removeAccountListener(refreshInbox);
            body.removeAccountListener(refreshBody);
        }
    }

    private static String saveLogin(MailVault vault, String fixtureValue) throws Exception {
        try (MailCredential login = new MailCredential("fixture-account", fixtureValue.toCharArray())) {
            vault.saveAccount(login);
        }
        return vault.accountRevision();
    }

}
