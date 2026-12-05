package io.github.mymayankyadav.lemma.mail;

import static org.junit.Assert.*;

import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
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
            List<MailMessage> rows = reader.index(credential, NOW);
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

    @Test public void packagedAngusHasOnlyImapProviders() {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.eclipse.angus.mail.smtp.SMTPTransport"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.eclipse.angus.mail.pop3.POP3Store"));
        assertEquals(Set.of("imap", "imaps"), Arrays.stream(Session.getInstance(new Properties()).getProviders())
            .map(Provider::getProtocol).collect(Collectors.toSet()));
    }

    @Test public void wrongTlsHostnameNeverReceivesTheLogin() throws Exception {
        try (Fixture server = new Fixture(1, true); MailCredential credential = login()) {
            ImapReadClient reader = server.client("127.0.0.1");
            assertThrows(MessagingException.class, () -> reader.index(credential, NOW));
            server.done();
            assertFalse(server.commands.stream().anyMatch(line -> line.equals("LOGIN")));
        }
    }

    @Test public void rejectsCredentialTextInAnOtherwiseValidSubject() {
        try (MailCredential credential = login()) {
            assertEquals("(Redacted subject)", credential.filterSubject("An unsafe trial-password subject"));
            assertEquals("Synthetic notice", credential.filterSubject("  Synthetic\nnotice "));
        }
    }

    private static MailCredential login() {
        return new MailCredential("fixture-user", "trial-password".toCharArray());
    }

    private static final class Fixture implements AutoCloseable {
        private final SSLServerSocket socket;
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private final Future<?> future;
        final List<String> commands = new CopyOnWriteArrayList<>();

        Fixture(int connections, boolean rejectsCertificate) throws IOException {
            socket = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket(0, 4,
                InetAddress.getByName("127.0.0.1"));
            socket.setSoTimeout(10000);
            future = worker.submit(() -> {
                for (int i = 0; i < connections; i++) {
                    try (SSLSocket client = (SSLSocket) socket.accept()) {
                        client.setSoTimeout(7000);
                        serve(client);
                    } catch (SSLHandshakeException refused) {
                        if (!rejectsCertificate) throw refused;
                    }
                }
                return null;
            });
        }

        ImapReadClient client(String host) {
            SSLSocketFactory trust = tls.getSocketFactory();
            return new ImapReadClient(new MailHost.Server(host, socket.getLocalPort(), false), trust);
        }

        private void serve(SSLSocket client) throws IOException {
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(),
                StandardCharsets.US_ASCII));
            OutputStream out = client.getOutputStream();
            send(out, "* OK [CAPABILITY IMAP4rev1 UNSELECT] Loopback IMAP\r\n");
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
                        + "* OK [UIDVALIDITY 77] validity\r\n* OK [UIDNEXT 43] next\r\n"
                        + tag + " OK [READ-ONLY] examine\r\n");
                } else if (command.startsWith("SEARCH ")) {
                    send(out, "* SEARCH 1\r\n" + tag + " OK search\r\n");
                } else if (command.startsWith("FETCH ") && command.contains("ENVELOPE")) {
                    send(out, "* 1 FETCH (UID 42 INTERNALDATE \"05-Dec-2026 01:20:00 +0000\" RFC822.SIZE 120"
                        + " ENVELOPE (\"Sat, 5 Dec 2026 01:20:00 +0000\" \"" + SUBJECT
                        + "\" NIL NIL NIL NIL NIL NIL NIL \"<fixture@example.invalid>\"))\r\n"
                        + tag + " OK fetch\r\n");
                } else if (command.startsWith("UID FETCH ")) {
                    send(out, "* 1 FETCH (UID 42)\r\n" + tag + " OK uid\r\n");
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
