package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.WireValues.integer;
import static io.github.mymayankyadav.lemma.gateway.WireValues.put;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONException;
import org.json.JSONObject;

/** Private Supabase Broadcast subscription. Broadcast bodies never enter the command parser. */
final class RealtimeSocket implements AutoCloseable {
    private static final int MAX_FRAME = 64 * 1024;
    private static final long HEARTBEAT_MS = 20_000;
    private static final String MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private final Supplier<CoreAccess.Credentials> credentials;
    private final String topic;
    private final Runnable wake;
    private final SiteAccessLeaseClient.Channel lease;
    private final SecureRandom random = new SecureRandom();
    private final Thread worker;
    private volatile SSLSocket socket;
    private volatile boolean closed;

    RealtimeSocket(Supplier<CoreAccess.Credentials> credentials, String topic, Runnable wake, SiteAccessLeaseClient.Channel lease) {
        this.lease = lease;
        this.credentials = credentials;
        this.topic = topic;
        this.wake = wake;
        worker = new Thread(this::loop, "lemma-realtime");
        worker.setDaemon(true);
        worker.start();
    }

    private void loop() {
        long retry = 500;
        while (!closed) {
            long sessionVersion = lease == null ? 0 : lease.sessionVersion();
            CoreAccess.Credentials current = credentials.get();
            if (current == null) {
                wake.run();
                if (lease == null) return;
            } else {
                try {
                    listen(current, sessionVersion);
                    retry = 500;
                } catch (IOException | JSONException unavailable) {
                    if (closed) return;
                }
            }
            try {
                Thread.sleep(retry);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
            retry = Math.min(retry * 2, 8_000);
        }
    }

    private void listen(CoreAccess.Credentials current, long sessionVersion) throws IOException, JSONException {
        String host = CoreAccess.ORIGIN.getHost();
        var factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        try (SSLSocket connected = (SSLSocket) factory.createSocket()) {
            socket = connected;
            if (closed) return;
            connected.connect(new InetSocketAddress(host, 443), 3500);
            connected.setSoTimeout(3500);
            var parameters = connected.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            connected.setSSLParameters(parameters);
            connected.startHandshake();
            InputStream input = new BufferedInputStream(connected.getInputStream());
            OutputStream output = connected.getOutputStream();
            handshake(host, current.key(), input, output);
            JSONObject config = put(new JSONObject(), "private", true);
            JSONObject join = put(new JSONObject(), "config", config);
            put(join, "access_token", current.token());
            message(output, topic, "phx_join", join, "1");
            long beat = uptime();
            var subscription = new Subscription(topic, wake, lease, sessionVersion, current.expiresAtMillis());
            int sequence = 1;
            try {
                while (!closed) {
                    if (lease != null && lease.sessionVersion() != sessionVersion) return;
                    long now = uptime();
                    if (!subscription.joined && now - beat > 10_000) throw new IOException("Realtime join timed out");
                    if (subscription.joined && now - beat >= HEARTBEAT_MS) {
                        if (subscription.pendingHeartbeat != null) throw new IOException("Realtime heartbeat timed out");
                        CoreAccess.Credentials updated = credentials.get();
                        if (updated == null || !current.token().equals(updated.token())) return;
                        subscription.pendingHeartbeat = Integer.toString(++sequence);
                        message(output, "phoenix", "heartbeat", new JSONObject(), subscription.pendingHeartbeat);
                        beat = now;
                        // An active window also catches up if a broadcast was lost while the socket was open.
                        wake.run();
                    }
                    int header;
                    try {
                        header = byteAt(input);
                    } catch (SocketTimeoutException idle) {
                        continue;
                    }
                    Frame frame = readFrame(input, header);
                    if (frame.opcode() == 8) return;
                    if (frame.opcode() == 9) {
                        frame(output, 10, frame.bytes());
                        continue;
                    }
                    if (frame.opcode() == 10) continue;
                    if (frame.opcode() != 1) throw new IOException("Unsupported Realtime message");
                    var event = new JSONObject(new String(frame.bytes(), StandardCharsets.UTF_8));
                    if (!subscription.receive(event)) return;
                }
            } finally {
                if (lease != null) lease.left();
            }
        } finally {
            socket = null;
        }
    }

    /** One private join on one physical connection. Only an acknowledged join delivers broadcasts. */
    static final class Subscription {
        private final String topic;
        private final Runnable wake;
        private final SiteAccessLeaseClient.Channel lease;
        private final long version;
        private final long expires;
        private boolean joined;
        private String pendingHeartbeat;

        Subscription(String topic, Runnable wake, SiteAccessLeaseClient.Channel lease, long version, long expires) {
            this.topic = topic;
            this.wake = wake;
            this.lease = lease;
            this.version = version;
            this.expires = expires;
        }

        boolean receive(JSONObject event) throws IOException, JSONException {
            String name = event.optString("event");
            String channel = event.optString("topic");
            String ref = event.optString("ref");
            JSONObject payload = event.optJSONObject("payload");
            if ("phx_error".equals(name) || "phx_close".equals(name)) return false;
            if ("phx_reply".equals(name) && payload != null) {
                if (!"ok".equals(payload.optString("status"))) throw new IOException("Realtime reply refused");
                if (topic.equals(channel) && "1".equals(ref) && !joined) {
                    joined = true;
                    if (lease != null) lease.joined(version, expires);
                    wake.run();
                }
                if ("phoenix".equals(channel) && ref.equals(pendingHeartbeat)) pendingHeartbeat = null;
            }
            if (joined && topic.equals(channel) && "broadcast".equals(name) && payload != null) {
                String broadcast = payload.optString("event");
                if ("command_pending".equals(broadcast)) wake.run();
                if (lease != null && "site_access_epoch".equals(broadcast)) {
                    long epoch = integer(payload.getJSONObject("payload"), "epoch");
                    if (!lease.epoch(epoch)) throw new IOException("Invalid site-access epoch");
                }
            }
            return true;
        }
    }

    private void handshake(String host, String apiKey, InputStream input, OutputStream output) throws IOException {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        // Supabase's v1.0.0 Phoenix envelopes are JSON objects. The JWT is sent in the private join only.
        String request = "GET /realtime/v1/websocket?apikey=" + apiKey + "&vsn=1.0.0 HTTP/1.1\r\n"
                + "Host: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + key + "\r\n\r\n";
        output.write(request.getBytes(StandardCharsets.US_ASCII));
        output.flush();
        if (!line(input).matches("HTTP/1\\.[01] 101(?: .*)?")) throw new IOException("Realtime upgrade refused");
        Map<String, String> headers = new HashMap<>();
        for (int i = 0; i < 64; i++) {
            String line = line(input);
            if (line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon <= 0 || i == 63) throw new IOException("Invalid Realtime upgrade");
            String name = line.substring(0, colon).toLowerCase(Locale.ROOT);
            if (headers.put(name, line.substring(colon + 1).trim()) != null) {
                throw new IOException("Duplicate Realtime header");
            }
        }
        try {
            byte[] accept = MessageDigest.getInstance("SHA-1").digest((key + MAGIC).getBytes(StandardCharsets.US_ASCII));
            if (!Base64.getEncoder().encodeToString(accept).equals(headers.get("sec-websocket-accept"))
                    || !"websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                throw new IOException("Invalid Realtime upgrade proof");
            }
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("Realtime upgrade unavailable", unavailable);
        }
    }

    private void message(OutputStream output, String channel, String event, JSONObject payload, String ref)
            throws IOException {
        JSONObject message = new JSONObject();
        put(message, "topic", channel);
        put(message, "event", event);
        put(message, "ref", ref);
        put(message, "payload", payload);
        frame(output, 1, message.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void frame(OutputStream output, int opcode, byte[] body) throws IOException {
        if (body.length > 0xffff) throw new IOException("Realtime frame too large");
        output.write(0x80 | opcode);
        if (body.length < 126) {
            output.write(0x80 | body.length);
        } else {
            output.write(0xfe);
            output.write(body.length >>> 8);
            output.write(body.length & 255);
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        output.write(mask);
        byte[] masked = new byte[body.length];
        for (int i = 0; i < body.length; i++) masked[i] = (byte) (body[i] ^ mask[i % 4]);
        output.write(masked);
        output.flush();
    }

    private record Frame(int opcode, byte[] bytes) {}

    private static Frame readFrame(InputStream input, int header) throws IOException {
        int opcode = header & 15;
        int size = byteAt(input);
        if ((header & 0xf0) != 0x80 || (size & 0x80) != 0 || opcode >= 8 && size > 125) {
            throw new IOException("Invalid Realtime frame");
        }
        if (size == 127) throw new IOException("Realtime frame too large");
        if (size == 126) size = (byteAt(input) << 8) | byteAt(input);
        if (size > MAX_FRAME) throw new IOException("Realtime frame too large");
        byte[] bytes = new byte[size];
        for (int offset = 0; offset < size;) {
            int count = input.read(bytes, offset, size - offset);
            if (count < 0) throw new EOFException();
            offset += count;
        }
        return new Frame(opcode, bytes);
    }

    private static String line(InputStream input) throws IOException {
        StringBuilder line = new StringBuilder();
        while (line.length() < 4096) {
            int next = byteAt(input);
            if (next == '\r' && byteAt(input) == '\n') return line.toString();
            if (next < 32 || next > 126) throw new IOException("Invalid Realtime upgrade text");
            line.append((char) next);
        }
        throw new IOException("Realtime upgrade line too long");
    }

    private static int byteAt(InputStream input) throws IOException {
        int value = input.read();
        if (value < 0) throw new EOFException();
        return value;
    }

    private static long uptime() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    @Override
    public void close() {
        closed = true;
        if (lease != null) lease.close();
        worker.interrupt();
        SSLSocket live = socket;
        if (live != null) {
            try {
                live.close();
            } catch (IOException ignored) {
                // No subsequent wake can authorize work after its window closes.
            }
        }
    }
}
