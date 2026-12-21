package io.github.mymayankyadav.lemma.bridge;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Process-local handoff. The owner key includes the signed-in session, not just the account. */
public final class ShareInbox {
    public record Batch(String id, String owner, String source, List<String> locations,
                        String hint, int droppedCount, String text, String subject, long generation) {}

    private final List<Batch> pending = new ArrayList<>();
    private final Map<String, Access> grants = new LinkedHashMap<>();
    private Batch last;
    private long lastAt;
    private long generation;

    public synchronized boolean offer(String owner, String source, List<String> locations, String hint,
                                      int droppedCount, String text, String subject, long now) {
        var files = new ArrayList<>(locations.subList(0, Math.min(ShareFilePolicy.LIMIT, locations.size())));
        // Android mirrors EXTRA_STREAM in ClipData and can redeliver a new Intent on resume.
        // A deliberate new pick has its own activity result and bypasses share redelivery checks.
        if ("share".equals(source) && last != null && now - lastAt < 2000
                && owner.equals(last.owner()) && files.equals(last.locations())
                && text.equals(last.text()) && subject.equals(last.subject())) return false;
        Batch item = new Batch(UUID.randomUUID().toString(), owner, source, files, hint,
            Math.max(droppedCount, locations.size() - files.size()), text, subject, generation);
        if ("share".equals(source)) {
            last = item;
            lastAt = now;
        }
        pending.add(item);
        return true;
    }

    public synchronized List<Batch> take(String owner, boolean picker) {
        List<Batch> result = new ArrayList<>();
        for (Batch item : pending) {
            if (owner.equals(item.owner()) && (!picker || "picker".equals(item.source()))) result.add(item);
        }
        pending.removeAll(result);
        return result;
    }

    public synchronized boolean hasFiles() {
        if (!grants.isEmpty()) return true;
        for (Batch item : pending) if (!item.locations().isEmpty()) return true;
        return false;
    }

    /** Keep the same delivery and item IDs until the individual items are acknowledged. */
    public synchronized JSONArray outstanding(String owner) throws JSONException {
        Map<String, JSONArray> grouped = new LinkedHashMap<>();
        Map<String, Integer> dropped = new LinkedHashMap<>();
        for (var item : grants.entrySet()) {
            Access grant = item.getValue();
            if (owner.equals(grant.owner)) {
                dropped.put(grant.id, grant.droppedCount);
                grouped.computeIfAbsent(grant.id, ignored -> new JSONArray()).put(grant.descriptor(item.getKey()));
            }
        }
        JSONArray deliveries = new JSONArray();
        for (var group : grouped.entrySet()) {
            deliveries.put(ShareIntakeAdapter.batch(group.getKey(), group.getValue(), dropped.get(group.getKey())));
        }
        return deliveries;
    }

    public synchronized JSONObject issue(Batch batch, String location, String name, String mime, long size, String status)
            throws JSONException {
        if (batch.generation() != generation || batch.owner().isEmpty()) return null;
        String ref = UUID.randomUUID().toString();
        Access access = new Access(batch, "ready".equals(status) ? location : "", name, mime, Math.max(0, size), status);
        grants.put(ref, access);
        return access.descriptor(ref);
    }

    @FunctionalInterface public interface Reader {
        InputStream open(String location) throws IOException;
    }

    /** Reserve once, then open outside the monitor so a blocked provider cannot prevent a discard. */
    public InputStream consume(String owner, String ref, Reader reader) throws IOException {
        Access access;
        String location;
        synchronized (this) {
            access = grants.get(ref);
            if (access == null || !"ready".equals(access.status) || owner.isEmpty() || !owner.equals(access.owner)) {
                return null;
            }
            access.status = "expired";
            location = access.location;
            access.location = "";
        }
        try {
            InputStream input = ShareFilePolicy.open(reader.open(location), access.mime, access.size);
            synchronized (this) {
                if (access != grants.get(ref) || generation != access.generation) {
                    input.close();
                    return null;
                }
                access.stream = input;
            }
            return new FilterInputStream(input) {
                @Override public void close() throws IOException {
                    synchronized (ShareInbox.this) { access.stream = null; }
                    super.close();
                }
            };
        } catch (IOException | RuntimeException failure) {
            synchronized (this) { access.status = "denied"; }
            throw failure;
        }
    }

    public synchronized void revoke(String owner, String id, List<String> refs) {
        for (String ref : refs) {
            Access access = grants.get(ref);
            if (access == null || !owner.equals(access.owner) || !id.equals(access.id)) continue;
            grants.remove(ref);
            access.close();
            if (last != null && id.equals(last.id())) last = null;
        }
    }

    /** Already exposed selections stop working at lock. A new delivery received while locked stays queued. */
    public synchronized void lock() {
        generation++;
        last = null;
        for (Access item : grants.values()) item.close();
        grants.clear();
        for (int i = 0; i < pending.size(); i++) {
            Batch batch = pending.get(i);
            pending.set(i, new Batch(batch.id(), batch.owner(), batch.source(), batch.locations(), batch.hint(),
                batch.droppedCount(), batch.text(), batch.subject(), generation));
        }
    }

    public synchronized void clear() {
        pending.clear();
        lock();
    }

    private static final class Access {
        final String owner, id, name, mime, source;
        final long size, generation;
        final int droppedCount;
        String status, location;
        InputStream stream;

        Access(Batch batch, String location, String name, String mime, long size, String status) {
            owner = batch.owner();
            id = batch.id();
            source = batch.source();
            generation = batch.generation();
            droppedCount = batch.droppedCount();
            this.location = location;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.status = status;
        }

        JSONObject descriptor(String ref) throws JSONException {
            return ShareIntakeAdapter.item(ref, name, mime, size, source, status);
        }

        void close() {
            if (stream != null) try { stream.close(); } catch (IOException ignored) {}
        }
    }
}
