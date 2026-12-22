package io.github.mymayankyadav.lemma.walk;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What a program on this emulator reaches, without starting Lemma: the app's server name must answer with this run's
 * code, and nothing outside may answer. Runs as any user, also as the app's own before its first start:
 * su UID env CLASSPATH=APK app_process / io.github.mymayankyadav.lemma.walk.WalkProbe SERVER PLACES
 * PLACES is a comma-separated list of tcp:ADDRESS:PORT, udp:ADDRESS:PORT and name:HOST.
 */
public final class WalkProbe {
    static final String REACHED = "reached";
    private static final int TIMEOUT_MS = 5_000;

    private WalkProbe() {}

    public static void main(String[] args) throws JSONException {
        System.out.println("WALK_PROBE " + look(args[0], args[1]));
    }

    static JSONObject look(String server, String places) throws JSONException {
        JSONObject said = new JSONObject();
        try {
            said.put("address", InetAddress.getByName(server).getHostAddress());
            said.put("answer", read(new URL("https://" + server + "/__walk")));
        } catch (Exception failure) {
            said.put("failure", failure.toString());
        }
        JSONObject outside = new JSONObject();
        for (String place : places.split(",")) {
            String result = attempt(place);
            outside.put(place, result);
            // The project's real address comes last: it is never tried once anything else outside could be reached.
            if (result.startsWith(REACHED)) break;
        }
        return said.put("outside", outside);
    }

    private static String read(URL url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        try (InputStream body = connection.getInputStream()) {
            byte[] text = new byte[512];
            int length = 0;
            for (int read; length < text.length && (read = body.read(text, length, text.length - length)) > 0;) length += read;
            return new String(text, 0, length, StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }

    /** "reached", or how it was refused. A datagram that could be sent counts as reached: nothing would say it was lost. */
    static String attempt(String place) {
        String[] parts = place.split(":", 2);
        try {
            if (parts[0].equals("name")) {
                return REACHED + " (" + InetAddress.getByName(parts[1]).getHostAddress() + ")";
            }
            int colon = parts[1].lastIndexOf(':');
            InetSocketAddress address = new InetSocketAddress(InetAddress.getByName(parts[1].substring(0, colon)),
                Integer.parseInt(parts[1].substring(colon + 1)));
            if (parts[0].equals("tcp")) {
                try (Socket socket = new Socket()) {
                    socket.connect(address, TIMEOUT_MS);
                    return REACHED;
                }
            }
            if (!parts[0].equals("udp")) return REACHED + " (unknown kind of place)";
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.connect(address);
                // Two single zero bytes: a refusal of the first can be reported with the second.
                for (int i = 0; i < 2; i++) {
                    socket.send(new DatagramPacket(new byte[1], 1));
                    Thread.sleep(150);
                }
                return REACHED;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return REACHED + " (interrupted)";
        } catch (java.io.IOException | RuntimeException refused) {
            return "refused: " + refused.getClass().getSimpleName() + ": " + refused.getMessage();
        }
    }
}
