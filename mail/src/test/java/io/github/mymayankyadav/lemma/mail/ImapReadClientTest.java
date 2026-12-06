package io.github.mymayankyadav.lemma.mail;

import static org.junit.Assert.*;

import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeUtility;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class ImapReadClientTest {
    @ClassRule public static final TemporaryFolder TEMP = new TemporaryFolder();

    private static final Instant NOW = Instant.parse("2026-12-05T08:00:00Z");
    private static final String SUBJECT = "Fixture announcement";
    private static final String BODY = "Body fixture only read when requested.";
    private static SSLContext tls;

    @BeforeClass public static void certificateForLoopbackServer() throws Exception {
        Path store = TEMP.getRoot().toPath().resolve("imap.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process key = new ProcessBuilder(keytool, "-genkeypair", "-noprompt", "-alias", "imap-fixture", "-keyalg",
            "RSA", "-keysize", "2048", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
            "-validity", "2", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "changeit")
            .redirectErrorStream(true).start();
        String output = new String(key.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(key.waitFor(15, TimeUnit.SECONDS));
        assertEquals(output, 0, key.exitValue());

        KeyStore local = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(store)) {
            local.load(input, "changeit".toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(local, "changeit".toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(local);
        tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
    }

    @Test public void indexOnlyFetchesEnvelopeAndBodyUsesPeekInAReadOnlyMailbox() throws Exception {
        try (Fixture server = new Fixture(2, false); MailCredential credential = login()) {
            ImapReadClient reader = server.client("localhost");
            List<MailMessage> rows = reader.index(credential, NOW, null).rows();
            assertEquals(1, rows.size());
            MailMessage item = rows.get(0);
            assertEquals(SUBJECT, item.subject());
            assertEquals(42, item.pointer().uid());
            assertEquals(77, item.pointer().uidValidity());
            assertEquals(Instant.parse("2026-12-05T01:20:00Z"), item.receivedAt());
            assertTrue(server.commands.stream().anyMatch(text -> text.contains("ENVELOPE")));
            assertFalse(server.commands.stream().anyMatch(text -> text.contains("BODY")));

            var command = LifeMailIndex.request(item).getJSONObject("p");
            var patch = command.getJSONObject("patch");
            assertEquals("life_mail_messages", command.getString("resource"));
            assertEquals("save", command.getString("operation"));
            Set<String> fields = new HashSet<>();
            patch.keys().forEachRemaining(fields::add);
            assertEquals(Set.of("message_key", "dedupe_key", "subject", "snippet", "received_at", "expires_at"),
                fields);
            assertEquals(item.pointer().key(), patch.getString("message_key"));
            assertEquals("", patch.getString("snippet"));
            assertFalse(command.toString().contains(BODY));

            MailBody message = reader.body(credential, item.pointer());
            assertEquals(BODY, message.text().trim());
            assertFalse(message.html());
            server.done();
            assertEquals(2, server.commands.stream().filter(line -> line.equals("EXAMINE INBOX")).count());
            assertTrue(server.commands.stream().anyMatch(line -> line.contains("BODY.PEEK[1]")));
            assertFalse(server.commands.stream().anyMatch(line -> line.contains("BODY.PEEK[2]")
                || line.contains("BODY.PEEK[]")));
        }
    }

    @Test public void redactsCredentialSubjectsBeforeTheyReachIndexCommands() throws Exception {
        record Subject(String header, String secret) {}
        List<Subject> subjects = List.of(
            new Subject("Your OTP is 728436", "728436"),
            new Subject(MimeUtility.encodeText("Verifi\u200Bcation\u00A0code: Z5J8K3", "UTF-8", "B"), "Z5J8K3"),
            new Subject("341827 is your Example code", "341827"),
            new Subject("Your Example code is 792461", "792461"),
            new Subject("Use 123456 to verify your email address", "123456"),
            new Subject("Your Apple Account Code is: 654321", "654321"),
            new Subject("Auth code: 482913", "482913"),
            new Subject("Recovery code: 511482", "511482"),
            new Subject("Authorization code: 813362", "813362"),
            new Subject("Backup code: 360841", "360841"),
            new Subject("Your recovery code is ZDPQWX", "ZDPQWX"),
            new Subject("Verification: 418260", "418260"),
            new Subject("Authentication: 726394", "726394"),
            new Subject(MimeUtility.encodeText("Código de verificación: 195826", "UTF-8", "B"), "195826"),
            new Subject(MimeUtility.encodeText("認証: 738462", "UTF-8", "B"), "738462"),
            new Subject("418260 is needed to continue", "418260"),
            new Subject("Recovery: ZDPQWX", "ZDPQWX"),
            new Subject("528416", "528416"),
            new Subject("Draft seminar programme is ready for review", null));
        List<Inbox> inboxes = new ArrayList<>();
        for (Subject subject : subjects) {
            int uid = 42 + inboxes.size();
            inboxes.add(new Inbox(77, uid + 1, uid, "05-Dec-2026", "01:20:00 +0000", subject.header()));
        }

        for (Fixture.TlsMode mode : List.of(Fixture.TlsMode.IMAPS, Fixture.TlsMode.STARTTLS)) {
            try (Fixture server = new Fixture(inboxes, mode, false); MailCredential credential = login()) {
                MailVault vault = testVault(server);
                vault.saveAccount(credential);
                MailIndexSync sync = new MailIndexSync(vault, server.client("localhost"));
                List<JSONObject> commands = new ArrayList<>();
                for (int i = 0; i < subjects.size(); i++) {
                    Subject subject = subjects.get(i);
                    String expected = subject.secret() == null ? subject.header() : "(Redacted subject)";
                    MailIndexSync.Result result = sync.run(() -> true, row -> commands.add(LifeMailIndex.request(row)), NOW);
                    assertEquals(MailIndexSync.Status.SYNCED, result.status());
                    assertEquals(i + 1, commands.size());
                    MailMessage message = result.recent().get(0);
                    assertEquals(inboxes.get(i).uid(), message.pointer().uid());
                    assertEquals(expected, message.subject());
                    JSONObject command = commands.get(i);
                    assertEquals(expected, command.getJSONObject("p").getJSONObject("patch").getString("subject"));
                    if (subject.secret() != null) assertFalse(command.toString().contains(subject.secret()));
                }
                server.done();
            }
        }
    }

    @Test public void retriesAnUnacknowledgedScanAndThenSyncsOnlyNewUids() throws Exception {
        Inbox initial = new Inbox(77, 43, 42, "05-Dec-2026");
        Inbox newer = new Inbox(77, 45, 44, "05-Dec-2026");
        Inbox reset = new Inbox(81, 4, 3, "05-Dec-2026");
        try (Fixture server = new Fixture(List.of(initial, initial, newer, newer, reset), false);
             MailCredential credential = login()) {
            MailVault vault = testVault(server);
            vault.saveAccount(credential);
            String revision = vault.accountRevision();
            MailIndexSync sync = new MailIndexSync(vault, server.client("localhost"));
            List<String> operations = new ArrayList<>();
            MailHost host = new MailHost() {
                @Override public String mailOwnerId() { return "fixture-owner"; }
                @Override public Server imscServer() { return server.endpoint("localhost"); }
                @Override public JSONObject writeMailIndex(String owner, JSONObject request) throws IOException {
                    assertEquals(mailOwnerId(), owner);
                    try {
                        String operation = request.getJSONObject("p").getString("operationId");
                        operations.add(operation);
                        return new JSONObject().put("operationId", operation)
                            .put("id", "5c91206e-2dc9-4340-8b2c-50187d640ac4")
                            .put("status", operations.size() == 1 ? "conflict" : "applied");
                    } catch (JSONException malformed) {
                        throw new IOException("Invalid index command fixture", malformed);
                    }
                }
            };
            List<Long> uploaded = new ArrayList<>();
            MailIndexSync.Writer writer = row -> {
                LifeMailIndex.upsert(host, host.mailOwnerId(), row);
                uploaded.add(row.pointer().uid());
            };
            MailIndexSync.Result rejected = sync.run(() -> true, writer, NOW);
            assertEquals(MailIndexSync.Status.RETRY, rejected.status());
            assertNull(vault.readIndex(revision));

            assertEquals(MailIndexSync.Status.SYNCED, sync.run(() -> true, writer, NOW).status());
            assertEquals(42, vault.readIndex(revision).uid());
            assertEquals(operations.get(0), operations.get(1));
            MailIndexSync.Result incremental = sync.run(() -> true, writer, NOW);
            assertEquals(MailIndexSync.Status.SYNCED, incremental.status());
            assertEquals(List.of(42L, 44L), uploaded);
            assertEquals(List.of(44L, 42L), incremental.recent().stream().map(row -> row.pointer().uid()).toList());
            assertEquals(44, vault.readIndex(revision).uid());

            assertEquals(incremental, sync.run(() -> true, writer, NOW));
            MailIndexSync.Result replaced = sync.run(() -> true, writer, NOW);
            assertEquals(MailIndexSync.Status.SYNCED, replaced.status());
            assertEquals(81, vault.readIndex(revision).validity());
            assertEquals(List.of(3L), replaced.recent().stream().map(row -> row.pointer().uid()).toList());

            server.done();
            assertEquals(List.of(42L, 44L, 3L), uploaded);
            assertEquals(3, server.commands.stream().filter(line -> line.startsWith("SEARCH SINCE")).count());
            assertEquals(1, server.commands.stream().filter(line -> line.startsWith("UID FETCH 43:44 ")).count());
            assertFalse(server.commands.stream().anyMatch(line -> line.contains("BODY")));
        }
    }

    @Test public void queuedInboxResultsCannotBeShownAfterTheLoginChanges() throws Exception {
        Inbox inbox = new Inbox(77, 43, 42, "05-Dec-2026");
        try (Fixture server = new Fixture(List.of(inbox, inbox), false); MailCredential credential = login()) {
            MailVault vault = testVault(server);
            vault.saveAccount(credential);
            MailIndexSync sync = new MailIndexSync(vault, server.client("localhost"));
            MailIndexSync.Result beforeReplacement = sync.run(() -> true, row -> {
                throw new IOException("Synthetic index failure");
            }, NOW);
            assertEquals(MailIndexSync.Status.RETRY, beforeReplacement.status());
            assertEquals(vault.accountRevision(), beforeReplacement.revision());
            assertEquals(1, beforeReplacement.recent().size());

            vault.saveAccount(credential);
            assertFalse(vault.withCurrentRevision(beforeReplacement.revision(),
                () -> fail("A result queued before login replacement must not publish")));

            MailIndexSync.Result beforeDisconnect = sync.run(() -> true, row -> {}, NOW);
            assertEquals(MailIndexSync.Status.SYNCED, beforeDisconnect.status());
            assertEquals(vault.accountRevision(), beforeDisconnect.revision());
            assertEquals(1, beforeDisconnect.recent().size());

            vault.disconnect();
            assertFalse(vault.withCurrentRevision(beforeDisconnect.revision(),
                () -> fail("A result queued before disconnect must not publish")));
            server.done();
        }
    }

    @Test public void indexSkipsMailOutsideTheInitialThirtyDays() throws Exception {
        try (Fixture server = new Fixture(List.of(new Inbox(77, 43, 42, "05-Nov-2026")), false);
             MailCredential credential = login()) {
            ImapReadClient.Scan first = server.client("localhost").index(credential, NOW, null);
            assertTrue(first.rows().isEmpty());
            assertEquals(42, first.highWater());
            server.done();
            String date = DateTimeFormatter.ofPattern("d-MMM-uuuu", Locale.US)
                .withZone(ZoneId.systemDefault()).format(NOW.minus(ImapReadClient.INITIAL_WINDOW).minus(Duration.ofDays(2)))
                .toUpperCase(Locale.ROOT);
            assertTrue(server.commands.stream().anyMatch(line -> line.contains("SINCE " + date)));
        }
    }

    @Test public void initialSyncDoesNotLoseEligibleMailAcrossTimeZones() throws Exception {
        Instant now = Instant.parse("2026-12-05T20:00:00Z");
        Inbox inbox = new Inbox(77, 43, 42, "05-Nov-2026", "21:00:00 +0000");
        TimeZone original = TimeZone.getDefault();
        try (Fixture server = new Fixture(List.of(inbox), false); MailCredential credential = login()) {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
            ImapReadClient.Scan first = server.client("localhost").index(credential, now, null);
            assertEquals(List.of(42L), first.rows().stream().map(row -> row.pointer().uid()).toList());
            assertEquals(42, first.highWater());
            server.done();
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test public void disconnectDuringAnUploadInvalidatesThePendingCheckpoint() throws Exception {
        try (Fixture server = new Fixture(1, false); MailCredential credential = login()) {
            MailVault vault = testVault(server);
            vault.saveAccount(credential);
            String revision = vault.accountRevision();
            MailIndexSync sync = new MailIndexSync(vault, server.client("localhost"));
            MailIndexSync.Result result = sync.run(() -> true, row -> vault.disconnect(), NOW);
            assertEquals(MailIndexSync.Status.DISABLED, result.status());
            assertTrue(result.recent().isEmpty());
            assertNull(vault.readIndex(revision));
            server.done();
        }
    }

    private static MailVault testVault(Fixture server) throws Exception {
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        return new MailVault(TEMP.newFolder().toPath(), "fixture-owner", server.endpoint("localhost"), () -> key);
    }

    @Test public void packagedAngusHasOnlyImapProviders() {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.eclipse.angus.mail.smtp.SMTPTransport"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.eclipse.angus.mail.pop3.POP3Store"));
        assertEquals(Set.of("imap", "imaps"), Arrays.stream(Session.getInstance(new Properties()).getProviders())
            .map(Provider::getProtocol).collect(Collectors.toSet()));
    }

    @Test public void wrongTlsHostnameNeverReceivesTheLogin() throws Exception {
        try (Fixture server = new Fixture(1, true); MailCredential credential = login()) {
            ImapReadClient reader = server.client("127.0.0.1");
            assertThrows(MessagingException.class, () -> reader.index(credential, NOW, null));
            server.done();
            assertFalse(server.commands.stream().anyMatch(line -> line.equals("LOGIN")));
        }
    }

    @Test public void startTlsUpgradesBeforeLoginAndStillUsesReadOnlyPeek() throws Exception {
        try (Fixture server = new Fixture(2, Fixture.TlsMode.STARTTLS, false);
             MailCredential credential = login()) {
            ImapReadClient client = server.client("localhost");
            MailMessage row = client.index(credential, NOW, null).rows().get(0);
            assertEquals(BODY, client.body(credential, row.pointer()).text().trim());
            server.done();
            assertEquals(2, server.commands.stream().filter("STARTTLS"::equals).count());
            assertEquals(2, server.commands.stream().filter("EXAMINE INBOX"::equals).count());
            assertTrue(server.commands.stream().anyMatch(line -> line.contains("BODY.PEEK[1]")));
        }
    }

    @Test public void missingStartTlsNeverFallsBackToSendingTheLogin() throws Exception {
        try (Fixture server = new Fixture(1, Fixture.TlsMode.NO_STARTTLS, false);
             MailCredential credential = login()) {
            assertThrows(MessagingException.class, () -> server.client("localhost").index(credential, NOW, null));
            server.done();
            assertFalse(server.commands.contains("LOGIN"));
        }
    }

    @Test public void rejectsCredentialTextInAnOtherwiseValidSubject() {
        try (MailCredential credential = new MailCredential("fixture-user", "fixture secret".toCharArray())) {
            assertEquals("(Redacted subject)", credential.filterSubject("An unsafe fixture secret subject"));
            assertEquals("(Redacted subject)", credential.filterSubject("An unsafe fixture\nsecret subject"));
            assertEquals("Synthetic notice", credential.filterSubject("  Synthetic\nnotice "));
        }
    }

    @Test public void screensTheFullSubjectBeforeTruncatingIt() {
        try (MailCredential credential = login()) {
            String prefix = "123456 " + "x".repeat(240);
            assertEquals("(Redacted subject)", credential.filterSubject(prefix + " is your one\u2011time code"));
            assertEquals(prefix.substring(0, 240), credential.filterSubject(prefix));
        }
    }

    private static MailCredential login() {
        return new MailCredential("fixture-user", "trial-password".toCharArray());
    }

    private record Inbox(long validity, long next, long uid, String date, String time, String subject) {
        Inbox(long validity, long next, long uid, String date, String time) {
            this(validity, next, uid, date, time, SUBJECT);
        }

        Inbox(long validity, long next, long uid, String date) {
            this(validity, next, uid, date, "01:20:00 +0000");
        }
    }

    private static final class Fixture implements AutoCloseable {
        private static final DateTimeFormatter IMAP_DATE = new DateTimeFormatterBuilder()
            .parseCaseInsensitive().appendPattern("d-MMM-uuuu").toFormatter(Locale.US);
        enum TlsMode { IMAPS, STARTTLS, NO_STARTTLS }
        private final TlsMode mode;
        private final ServerSocket socket;
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private final Future<?> future;
        final List<String> commands = new CopyOnWriteArrayList<>();

        Fixture(int connections, boolean rejectsCertificate) throws IOException {
            this(connections, TlsMode.IMAPS, rejectsCertificate);
        }

        Fixture(int connections, TlsMode mode, boolean rejectsCertificate) throws IOException {
            this(Collections.nCopies(connections, new Inbox(77, 43, 42, "05-Dec-2026")), mode, rejectsCertificate);
        }

        Fixture(List<Inbox> connections, boolean rejectsCertificate) throws IOException {
            this(connections, TlsMode.IMAPS, rejectsCertificate);
        }

        private Fixture(List<Inbox> connections, TlsMode mode, boolean rejectsCertificate) throws IOException {
            this.mode = mode;
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            socket = mode == TlsMode.IMAPS ? tls.getServerSocketFactory().createServerSocket(0, 4, loopback)
                : new ServerSocket(0, 4, loopback);
            socket.setSoTimeout(10000);
            future = worker.submit(() -> {
                for (Inbox inbox : connections) {
                    try (Socket client = socket.accept()) {
                        client.setSoTimeout(7000);
                        if (mode == TlsMode.IMAPS) {
                            send(client.getOutputStream(), "* OK [CAPABILITY IMAP4rev1 UNSELECT] Loopback IMAP\r\n");
                            serve(client, inbox);
                        } else {
                            startTls(client, inbox);
                        }
                    } catch (SSLHandshakeException | SocketException refused) {
                        if (!rejectsCertificate) throw refused;
                    }
                }
                return null;
            });
        }

        MailHost.Server endpoint(String host) {
            return new MailHost.Server(host, socket.getLocalPort(), mode != TlsMode.IMAPS);
        }

        ImapReadClient client(String host) {
            SSLSocketFactory trust = tls.getSocketFactory();
            return new ImapReadClient(endpoint(host), trust);
        }

        private void startTls(Socket client, Inbox inbox) throws IOException {
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(),
                StandardCharsets.US_ASCII));
            OutputStream out = client.getOutputStream();
            if (mode == TlsMode.NO_STARTTLS) {
                send(out, "* OK [CAPABILITY IMAP4rev1 UNSELECT] Loopback IMAP\r\n");
                String followup = reader.readLine();
                if (followup == null) return;
                int delimiter = followup.indexOf(' ');
                assertEquals("LOGOUT", followup.substring(delimiter + 1));
                send(out, "* BYE done\r\n" + followup.substring(0, delimiter) + " OK logout\r\n");
                return;
            }
            send(out, "* OK [CAPABILITY IMAP4rev1 UNSELECT STARTTLS] Loopback IMAP\r\n");
            String line = reader.readLine();
            assertNotNull(line);
            int split = line.indexOf(' ');
            String tag = line.substring(0, split);
            assertEquals("STARTTLS", line.substring(split + 1));
            commands.add("STARTTLS");
            send(out, tag + " OK start TLS\r\n");
            try (SSLSocket encrypted = (SSLSocket) tls.getSocketFactory()
                    .createSocket(client, "localhost", client.getPort(), true)) {
                encrypted.setUseClientMode(false);
                encrypted.startHandshake();
                serve(encrypted, inbox);
            }
        }

        private void serve(Socket client, Inbox inbox) throws IOException {
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(),
                StandardCharsets.US_ASCII));
            OutputStream out = client.getOutputStream();
            String line;
            while ((line = reader.readLine()) != null) {
                int split = line.indexOf(' ');
                String tag = line.substring(0, split);
                String words = line.substring(split + 1);
                String command = words.toUpperCase(Locale.ROOT);
                commands.add(command.startsWith("LOGIN ") ? "LOGIN" : command);
                if (command.startsWith("LOGIN ")) {
                    if (!words.contains("fixture-user") || !words.contains("trial-password")) {
                        throw new IOException("Wrong synthetic account");
                    }
                    send(out, tag + " OK login\r\n");
                } else if (command.equals("CAPABILITY")) {
                    send(out, "* CAPABILITY IMAP4rev1 UNSELECT\r\n" + tag + " OK capability\r\n");
                } else if (command.equals("EXAMINE INBOX")) {
                    send(out, "* FLAGS (\\Seen)\r\n* 1 EXISTS\r\n* 0 RECENT\r\n"
                        + "* OK [UIDVALIDITY " + inbox.validity() + "] validity\r\n"
                        + "* OK [UIDNEXT " + inbox.next() + "] next\r\n"
                        + tag + " OK [READ-ONLY] examine\r\n");
                } else if (command.startsWith("SEARCH SINCE ")) {
                    LocalDate since = LocalDate.parse(command.split(" ")[2], IMAP_DATE);
                    LocalDate received = LocalDate.parse(inbox.date(), IMAP_DATE);
                    send(out, (received.isBefore(since) ? "* SEARCH" : "* SEARCH 1") + "\r\n"
                        + tag + " OK search\r\n");
                } else if (command.startsWith("FETCH ") && command.contains("ENVELOPE")) {
                    send(out, "* 1 FETCH (UID " + inbox.uid() + " INTERNALDATE \"" + inbox.date()
                        + " " + inbox.time() + "\" RFC822.SIZE 120"
                        + " ENVELOPE (\"Sat, 5 Dec 2026 01:20:00 +0000\" \"" + inbox.subject()
                        + "\" NIL NIL NIL NIL NIL NIL NIL \"<fixture@example.invalid>\"))\r\n"
                        + tag + " OK fetch\r\n");
                } else if (command.startsWith("UID FETCH ")) {
                    String[] range = command.split(" ")[2].split(":");
                    long low = Long.parseLong(range[0]);
                    long high = range.length == 1 ? low
                        : range[1].equals("*") ? inbox.next() - 1 : Long.parseLong(range[1]);
                    if (low <= inbox.uid() && inbox.uid() <= high) {
                        send(out, "* 1 FETCH (UID " + inbox.uid() + ")\r\n");
                    }
                    send(out, tag + " OK uid\r\n");
                } else if (command.startsWith("FETCH ") && command.contains("BODYSTRUCTURE")) {
                    send(out, "* 1 FETCH (BODYSTRUCTURE ((\"TEXT\" \"PLAIN\" (\"CHARSET\" \"US-ASCII\") NIL NIL"
                        + " \"7BIT\" " + BODY.length() + " 1 NIL NIL NIL NIL) "
                        + "(\"APPLICATION\" \"PDF\" (\"NAME\" \"large.pdf\") NIL NIL \"BASE64\" 2097152 NIL "
                        + "(\"ATTACHMENT\" (\"FILENAME\" \"large.pdf\")) NIL NIL)"
                        + " \"MIXED\" (\"BOUNDARY\" \"fixture\") NIL NIL NIL))\r\n"
                        + tag + " OK bodystructure\r\n");
                } else if (command.startsWith("FETCH ") && command.contains("BODY.PEEK[1]")) {
                    send(out, "* 1 FETCH (BODY[1]<0> {" + BODY.length() + "}\r\n" + BODY + ")\r\n"
                        + tag + " OK peek\r\n");
                } else if (command.equals("NOOP") || command.equals("UNSELECT") || command.equals("CLOSE")) {
                    send(out, tag + " OK done\r\n");
                } else if (command.equals("LOGOUT")) {
                    send(out, "* BYE done\r\n" + tag + " OK logout\r\n");
                    return;
                } else {
                    send(out, tag + " BAD unexpected command\r\n");
                    throw new IOException("Unexpected IMAP command " + command);
                }
            }
        }

        void done() throws Exception {
            try {
                future.get(15, TimeUnit.SECONDS);
            } catch (ExecutionException failure) {
                throw new AssertionError(failure.getCause());
            }
        }

        @Override public void close() throws IOException {
            socket.close();
            worker.shutdownNow();
        }

        private static void send(OutputStream out, String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }
}
