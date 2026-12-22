package io.github.mymayankyadav.lemma.bridge;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Process-local handoff. The owner key includes the signed-in session, not just the account. */
public final class ShareInbox {
    /** The streams are the addresses exactly as sent, for a web client without file intake. Null when it has none. */
    public record Batch(String id, String owner, String source, List<String> locations, List<String> streams,
                        String hint, int droppedCount, String text, String subject, long generation) {
        private Batch at(long generation) { return with(owner, generation); }

        private Batch with(String owner, long generation) {
            return new Batch(id, owner, source, locations, streams, hint, droppedCount, text, subject, generation);
        }
    }

    /** One answer for the web layer, with the batches it was read from. */
    public record Answer(long generation, List<Batch> batches, JSONArray items) {}

    private final List<Batch> pending = new ArrayList<>();
    // Taken for reading, but not in the web layer yet.
    private final Map<String, Batch> reading = new LinkedHashMap<>();
    private final Map<String, Access> grants = new LinkedHashMap<>();
    private Batch last;
    private long lastAt;
    private long generation;

    public synchronized boolean offer(String owner, String source, List<String> locations, String hint,
                                      int droppedCount, String text, String subject, long now) {
        return offer(owner, source, locations, null, hint, droppedCount, text, subject, now);
    }

    public synchronized boolean offer(String owner, String source, List<String> locations, List<String> streams,
                                      String hint, int droppedCount, String text, String subject, long now) {
        var files = new ArrayList<>(locations.subList(0, Math.min(ShareFilePolicy.LIMIT, locations.size())));
        // Android mirrors EXTRA_STREAM in ClipData and can redeliver a new Intent on resume.
        // A deliberate new pick has its own activity result and bypasses share redelivery checks.
        if ("share".equals(source) && last != null && now - lastAt < 2000
                && owner.equals(last.owner()) && files.equals(last.locations())
                && text.equals(last.text()) && subject.equals(last.subject())) return false;
        Batch item = new Batch(UUID.randomUUID().toString(), owner, source, files, streams, hint,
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
        for (Batch item : result) reading.put(item.id(), item);
        return result;
    }

    /** A web client without file intake gets each Android share once, also one that arrived before sign-in. */
    public synchronized List<Batch> takeStreams(String owner) {
        List<Batch> result = new ArrayList<>();
        for (Batch item : pending) {
            if (item.streams() != null && (item.owner().isEmpty() || owner.equals(item.owner()))) result.add(item);
        }
        pending.removeAll(result);
        // Such a client cannot ask for a file again, so a share that lost its addresses ends here.
        pending.removeIf(item -> item.streams() == null && "share".equals(item.source()) && owner.equals(item.owner()));
        for (Batch item : result) reading.put(item.id(), item);
        return result;
    }

    /** Copies are made once, so a lock does not hold them back. After an account change the shares wait again. */
    public synchronized JSONArray deliverStreams(Answer answer, boolean allowed) {
        restore(answer.batches());
        if (!allowed) return new JSONArray();
        for (Batch item : answer.batches()) pending.removeIf(waiting -> item.id().equals(waiting.id()));
        return answer.items();
    }

    public synchronized long generation() { return generation; }

    /** Hand over an answer that no lock has overtaken. Otherwise its batches wait for the next request. */
    public synchronized JSONArray deliver(Answer answer, boolean allowed) {
        if (!allowed || answer.generation() != generation) {
            restore(answer.batches());
            return new JSONArray();
        }
        for (Batch item : answer.batches()) reading.remove(item.id());
        return answer.items();
    }

    /** Batches that never reached the web layer go back ahead of newer shares. Their references end. */
    public synchronized void restore(List<Batch> batches) {
        List<Batch> waiting = new ArrayList<>();
        for (Batch item : batches) {
            if (reading.remove(item.id()) == null) continue;
            grants.values().removeIf(access -> item.id().equals(access.id));
            waiting.add(item.at(generation));
        }
        pending.addAll(0, waiting);
    }

    /** Whether anything, text included, has not reached the web layer yet. */
    public synchronized boolean waiting() { return !pending.isEmpty() || !reading.isEmpty(); }

    public synchronized boolean hasFiles() {
        if (!grants.isEmpty()) return true;
        for (Batch item : pending) if (!item.locations().isEmpty()) return true;
        for (Batch item : reading.values()) if (!item.locations().isEmpty()) return true;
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
            // Only the web layer can redeem a reference, so it has this delivery.
            reading.remove(access.id);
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

    /** Already exposed selections stop working at lock. A delivery that is new or still being read stays queued. */
    public synchronized void lock() {
        generation++;
        last = null;
        for (Access item : grants.values()) item.close();
        grants.clear();
        restore(new ArrayList<>(reading.values()));
        pending.replaceAll(batch -> batch.at(generation));
    }

    /** A share waits for the account it was sent to. One that arrived signed out goes to the next account. */
    public synchronized void signIn(String owner, Predicate<String> sameAccount) {
        lock();
        List<Batch> kept = new ArrayList<>();
        for (Batch item : pending) {
            if (item.owner().isEmpty() || sameAccount.test(item.owner())) {
                kept.add(owner.isEmpty() ? item : item.with(owner, item.generation()));
            }
        }
        clear();
        for (Batch item : kept) pending.add(item.at(generation));
    }

    public synchronized void clear() {
        pending.clear();
        reading.clear();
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
