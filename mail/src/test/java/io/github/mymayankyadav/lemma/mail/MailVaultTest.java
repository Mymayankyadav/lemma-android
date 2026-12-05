package io.github.mymayankyadav.lemma.mail;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Instant;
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
        assertNull(vault.readBody(POINTER, NOW));
        MailBody body = new MailBody("fixture mail body", false);
        vault.cacheBody(POINTER, body, NOW);
        assertEquals(body, vault.readBody(POINTER, NOW.plus(MailVault.BODY_TTL).minusMillis(1)));
        try (var paths = Files.walk(root)) {
            Path stored = paths.filter(Files::isRegularFile).findFirst().orElseThrow();
            assertFalse(new String(Files.readAllBytes(stored), StandardCharsets.UTF_8).contains(body.text()));
        }
        assertNull(vault.readBody(POINTER, NOW.plus(MailVault.BODY_TTL)));
        vault.cacheBody(POINTER, body, NOW);
        vault.purgeExpired(NOW.plus(MailVault.BODY_TTL));
        assertNull(vault.readBody(POINTER, NOW));
        vault.cacheBody(POINTER, body, NOW);
        vault.disconnect();
        assertNull(vault.readBody(POINTER, NOW));
        assertFalse(vault.hasAccount());
    }
}
