package io.github.mymayankyadav.lemma.canary;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Closed v1 grammar for the pinned Core Pad exporter. Validation never rewrites the bytes. */
record PadSavePayload(String mime, String title, byte[] bytes) {
    static final int MAX_BYTES = 1_000_000;
    private static final int NOTES_MAX = 65_536;
    private static final int STROKES_MAX = 96;
    private static final int POINTS_MAX = 256;
    private static final int WIDTH = 640;
    private static final int HEIGHT = 400;
    private static final Pattern INTEGER = Pattern.compile("0|[1-9][0-9]{0,4}");
    private static final String HTML_START = "<!doctype html><html lang=\"en\"><meta charset=\"utf-8\">"
        + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><title>Lemma Pad</title>"
        + "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src &#39;none&#39;; style-src &#39;unsafe-inline&#39;\">"
        + "<style>body{font:1rem system-ui;margin:2rem;color:#141413;background:#faf9f5}"
        + "pre{white-space:pre-wrap;overflow-wrap:anywhere}svg{width:100%;max-width:640px;border:1px solid #e8e6dc}</style>"
        + "<main><h1>Lemma Pad</h1><h2>Notes</h2><pre>\n";
    private static final String HTML_INK = "</pre><h2>Ink</h2>"
        + "<svg role=\"img\" aria-label=\"Exported Pad ink\" xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 640 400\">"
        + "<g fill=\"none\" stroke=\"currentColor\" stroke-width=\"3\" stroke-linecap=\"round\" stroke-linejoin=\"round\">";
    private static final String HTML_END = "</g></svg></main></html>";
    private static final String PATH_START = "<path d=\"M";
    private static final String PATH_END = "\"/>";

    static PadSavePayload read(char format, String snapshot) {
        if (snapshot.isEmpty() || snapshot.length() > MAX_BYTES) return null;
        try {
            var utf8 = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(snapshot));
            if (utf8.remaining() > MAX_BYTES) return null;
            if (format == 'b') validateBackup(snapshot);
            else if (format == 'h') validateReadable(snapshot);
            else return null;
            byte[] bytes = new byte[utf8.remaining()];
            utf8.get(bytes);
            return format == 'b' ? new PadSavePayload("application/json", "lemma-pad.json", bytes)
                : new PadSavePayload("text/html", "lemma-pad.html", bytes);
        } catch (IOException | IllegalArgumentException | IllegalStateException invalid) {
            return null;
        }
    }

    private static void validateBackup(String snapshot) throws IOException {
        try (var json = new JsonReader(new StringReader(snapshot))) {
            json.setLenient(false);
            json.beginObject();
            name(json, "format");
            check("lemma-pad".equals(string(json)));
            name(json, "version");
            check(integer(json, 1) == 1);
            name(json, "notes");
            json.beginObject();
            name(json, "text");
            int length = string(json).length();
            check(length <= NOTES_MAX);
            name(json, "start");
            int start = integer(json, length);
            name(json, "end");
            int end = integer(json, length);
            name(json, "direction");
            String direction = string(json);
            check(start <= end && ("none".equals(direction) || (start < end
                && ("forward".equals(direction) || "backward".equals(direction)))));
            json.endObject();
            name(json, "ink");
            json.beginObject();
            name(json, "width");
            check(integer(json, WIDTH) == WIDTH);
            name(json, "height");
            check(integer(json, HEIGHT) == HEIGHT);
            name(json, "strokes");
            json.beginArray();
            int strokes = 0;
            while (json.hasNext()) {
                check(++strokes <= STROKES_MAX);
                json.beginArray();
                int points = 0;
                while (json.hasNext()) {
                    check(++points <= POINTS_MAX);
                    json.beginObject();
                    name(json, "x");
                    integer(json, WIDTH);
                    name(json, "y");
                    integer(json, HEIGHT);
                    if (points == 1 && json.hasNext()) {
                        name(json, "brush");
                        json.beginObject();
                        name(json, "width");
                        check(json.peek() == JsonToken.NUMBER);
                        double width = json.nextDouble();
                        check(width >= 1 && width <= 20);
                        name(json, "accent");
                        json.nextBoolean();
                        json.endObject();
                    }
                    json.endObject();
                }
                check(points > 0);
                json.endArray();
            }
            json.endArray();
            json.endObject();
            json.endObject();
            check(json.peek() == JsonToken.END_DOCUMENT);
        }
    }

    private static void name(JsonReader json, String key) throws IOException {
        check(key.equals(json.nextName()));
    }

    private static String string(JsonReader json) throws IOException {
        check(json.peek() == JsonToken.STRING);
        return json.nextString();
    }

    private static int integer(JsonReader json, int limit) throws IOException {
        check(json.peek() == JsonToken.NUMBER);
        String value = json.nextString();
        check(INTEGER.matcher(value).matches());
        int number = Integer.parseInt(value);
        check(number <= limit);
        return number;
    }

    private static void validateReadable(String html) {
        check(html.startsWith(HTML_START) && html.endsWith(HTML_END));
        int ink = html.indexOf('<', HTML_START.length());
        check(ink >= 0 && html.startsWith(HTML_INK, ink));
        for (int cursor = HTML_START.length(); cursor < ink; cursor++) {
            switch (html.charAt(cursor)) {
                case '>' -> throw new IllegalArgumentException();
                case '&' -> {
                    if (html.startsWith("&amp;", cursor)) cursor += 4;
                    else if (html.startsWith("&lt;", cursor) || html.startsWith("&gt;", cursor)) cursor += 3;
                    else throw new IllegalArgumentException();
                }
                default -> { }
            }
        }
        int cursor = ink + HTML_INK.length();
        int end = html.length() - HTML_END.length();
        int strokes = 0;
        while (cursor < end) {
            check(++strokes <= STROKES_MAX && html.startsWith(PATH_START, cursor));
            int close = html.indexOf('"', cursor + PATH_START.length());
            check(close > cursor && close - cursor < 2_060 && html.startsWith(PATH_END, close));
            validatePath(html.substring(cursor + PATH_START.length(), close));
            cursor = close + PATH_END.length();
        }
        check(cursor == end);
    }

    private static void validatePath(String path) {
        boolean dot = path.endsWith("h.01");
        int line = path.indexOf('L');
        check(dot ? line == -1 : line > 0);
        String first = dot ? path.substring(0, path.length() - 4) : path.substring(0, line);
        String[] initial = first.split(" ", -1);
        check(initial.length == 2);
        coordinate(initial[0], WIDTH);
        coordinate(initial[1], HEIGHT);
        if (dot) return;
        String[] rest = path.substring(line + 1).split(" ", -1);
        check(rest.length >= 2 && rest.length % 2 == 0 && rest.length / 2 < POINTS_MAX);
        for (int point = 0; point < rest.length; point += 2) {
            coordinate(rest[point], WIDTH);
            coordinate(rest[point + 1], HEIGHT);
        }
    }

    private static void coordinate(String value, int limit) {
        check(value.length() <= 3 && INTEGER.matcher(value).matches() && Integer.parseInt(value) <= limit);
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }
}
