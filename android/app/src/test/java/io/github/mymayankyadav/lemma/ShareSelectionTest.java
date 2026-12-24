package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.bridge.ShareFilePolicy;
import io.github.mymayankyadav.lemma.bridge.ShareInbox;
import io.github.mymayankyadav.lemma.bridge.ShareIntakeAdapter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public final class ShareSelectionTest {
    private static final String A = "owner-a-generation-one";
    private static final String B = "owner-b-generation-one";
    private static final String LOCATION = "content://docs.local/chapter";
    private static final byte[] PDF = "%PDF-1.7".getBytes(StandardCharsets.US_ASCII);
    private final ShareInbox inbox = new ShareInbox();

    private boolean share(long now) {
        return inbox.offer(A, "share", List.of(LOCATION), "application/pdf", 0, "", "", now);
    }

    private String issue(ShareInbox.Batch batch) throws Exception {
        return inbox.issue(batch, LOCATION, "chapter.pdf", "application/pdf", PDF.length, "ready")
            .getString("transientRef");
    }

    private static int count(InputStream stream) throws IOException {
        int count = 0;
        byte[] buffer = new byte[1024];
        try (stream) {
            for (int read; (read = stream.read(buffer)) != -1; ) count += read;
        }
        return count;
    }

    @Test public void onlyGrantedContentFromTheCurrentAndroidProfileIsEligible() {
        assertTrue(ShareFilePolicy.contentSource(LOCATION, "app.fileprovider"));
        for (String source : List.of("file:///external/image", "https://docs.local/chapter",
                "content://10@remote/doc", "content://10%40remote/doc", "content://app.fileprovider/doc",
                "content:///missing", "content://host", "content://host/a#part", "content://../")) {
            assertFalse(source, ShareFilePolicy.contentSource(source, "app.fileprovider"));
        }
    }

    @Test public void validatesMimeExtensionAndActualBytesIndependently() throws Exception {
        assertEquals("application/pdf", ShareFilePolicy.type("chapter.PDF", "application/octet-stream"));
        assertEquals("text/markdown", ShareFilePolicy.type("read.md", "text/plain"));
        assertEquals("text/csv", ShareFilePolicy.type("data.csv", "text/csv; charset=UTF-8"));
        assertEquals("image/png", ShareFilePolicy.type("receipt.png", "image/*"));
        assertEquals("", ShareFilePolicy.type("receipt.png", "image/svg+xml"));
        assertEquals("", ShareFilePolicy.type("receipt.png", "application/pdf"));
        assertEquals("", ShareFilePolicy.type("app.svg", "image/svg+xml"));
        assertEquals(PDF.length, count(ShareFilePolicy.open(new ByteArrayInputStream(PDF), "application/pdf", PDF.length)));
        assertThrows(IOException.class, () -> ShareFilePolicy.open(new ByteArrayInputStream(PDF), "image/jpeg", PDF.length));
        assertThrows(IOException.class, () -> ShareFilePolicy.open(
            new ByteArrayInputStream("<svg/>".getBytes(StandardCharsets.UTF_8)), "text/markdown", -1));
    }

    @Test public void boundsTheRealStreamEvenIfTheProviderLiesOrOmitsSize() throws Exception {
        assertThrows(IOException.class, () -> ShareFilePolicy.open(null, "application/pdf", PDF.length));
        for (long size : new long[] {0, PDF.length - 1, PDF.length + 1, ShareFilePolicy.MAX_BYTES + 1}) {
            assertThrows(IOException.class, () -> count(ShareFilePolicy.open(
                new ByteArrayInputStream(PDF), "application/pdf", size)));
        }
        InputStream over = new InputStream() {
            long left = ShareFilePolicy.MAX_BYTES + 1;
            @Override public int read() { return left-- > 0 ? 'a' : -1; }
            @Override public int read(byte[] bytes, int off, int len) {
                if (left <= 0) return -1;
                int count = (int) Math.min(left, len);
                left -= count;
                java.util.Arrays.fill(bytes, off, off + count, (byte) 'a');
                return count;
            }
        };
        assertThrows(IOException.class, () -> count(ShareFilePolicy.open(over, "text/csv", -1)));
    }

    @Test public void coldStartRotationAndRedeliveryKeepOneSelection() throws Exception {
        assertTrue(share(10));
        assertFalse(share(11));
        assertTrue(inbox.take(B, false).isEmpty());
        var deliveries = inbox.take(A, false);
        assertEquals(1, deliveries.size());
        var item = deliveries.get(0);
        String ref = issue(item);
        assertTrue(ShareIntakeAdapter.validRef(ref));
        assertFalse(ShareIntakeAdapter.validRef(LOCATION));
        assertTrue(inbox.take(A, false).isEmpty());
        assertEquals(0, inbox.outstanding(B).length());
        String replay = inbox.outstanding(A).toString();
        assertEquals(replay, inbox.outstanding(A).toString());
        assertFalse(replay.contains(LOCATION));
        assertFalse(replay.contains(A));
        assertTrue(replay.contains(ref));
        assertTrue(share(3000));
        assertNotEquals(item.id(), inbox.take(A, false).get(0).id());
    }

    @Test public void multipleShareKeepsOrderAndCancellationDoesNotDrainIt() {
        assertTrue(inbox.offer(A, "share", List.of("1", "2", "3", "4", "5", "6"), "*/*", 0, "", "", 0));
        assertTrue(inbox.take(A, true).isEmpty());
        var batch = inbox.take(A, false).get(0);
        assertEquals(List.of("1", "2", "3", "4", "5"), batch.locations());
        assertEquals(1, batch.droppedCount());
        assertTrue(inbox.offer(A, "picker", List.of(LOCATION), "application/pdf", 0, "", "", 1));
        assertEquals("picker", inbox.take(A, true).get(0).source());
    }

    @Test public void oneUseReferencesAreBoundToOwnerAndProcess() throws Exception {
        share(0);
        var batch = inbox.take(A, false).get(0);
        String ref = issue(batch);
        AtomicInteger reads = new AtomicInteger();
        ShareInbox.Reader reader = source -> {
            reads.incrementAndGet();
            return new ByteArrayInputStream(PDF);
        };
        assertNull(inbox.consume(B, ref, reader));
        assertNull(new ShareInbox().consume(A, ref, reader));
        assertEquals(0, reads.get());
        assertEquals(PDF.length, count(inbox.consume(A, ref, reader)));
        assertNull(inbox.consume(A, ref, reader));
        assertEquals(1, reads.get());
        inbox.revoke(B, batch.id(), List.of(ref));
        inbox.revoke(A, "other-delivery", List.of(ref));
        assertEquals(1, inbox.outstanding(A).length());
        inbox.revoke(A, batch.id(), List.of(ref));
        inbox.revoke(A, batch.id(), List.of(ref));
        assertEquals(0, inbox.outstanding(A).length());
    }

    @Test public void deniedAndDiscardedSiblingsCannotDisturbUsableFiles() throws Exception {
        share(0);
        var batch = inbox.take(A, false).get(0);
        String discarded = issue(batch), denied = issue(batch), usable = issue(batch);
        inbox.revoke(A, batch.id(), List.of(discarded));
        assertNull(inbox.consume(A, discarded, source -> { throw new AssertionError(); }));
        assertThrows(SecurityException.class, () -> inbox.consume(A, denied, source -> { throw new SecurityException(); }));
        JSONArray remaining = inbox.outstanding(A).getJSONObject(0).getJSONArray("references");
        assertEquals(2, remaining.length());
        assertEquals("denied", remaining.getJSONObject(0).getString("accessState"));
        assertEquals("ready", remaining.getJSONObject(1).getString("accessState"));
        assertEquals(PDF.length, count(inbox.consume(A, usable, source -> new ByteArrayInputStream(PDF))));
    }

    @Test public void lockAndSignOutInvalidatePendingReadsButRetainNewLockedShares() throws Exception {
        share(0);
        var batch = inbox.take(A, false).get(0);
        String ref = issue(batch);
        InputStream open = inbox.consume(A, ref, source -> new ByteArrayInputStream(PDF));
        inbox.lock();
        assertThrows(IOException.class, open::read);
        assertEquals(0, inbox.outstanding(A).length());
        assertNull(inbox.issue(batch, LOCATION, "page.pdf", "application/pdf", PDF.length, "ready"));
        assertTrue(share(100));
        assertEquals(1, inbox.take(A, false).size());
        assertTrue(share(4000));
        inbox.clear();
        assertFalse(inbox.hasFiles());
    }

    private static ShareInbox.Answer answer(ShareInbox inbox, List<ShareInbox.Batch> batches) {
        return new ShareInbox.Answer(inbox.generation(), batches, new JSONArray().put("selection"));
    }

    @Test public void lockWhileAProviderAnswersKeepsTheSelection() throws Exception {
        inbox.offer(A, "share", List.of(LOCATION, "content://docs.local/second"), "application/pdf", 0, "", "", 0);
        var taken = inbox.take(A, false);
        var started = answer(inbox, taken);
        issue(taken.get(0));
        inbox.offer(A, "share", List.of("content://docs.local/later"), "application/pdf", 0, "", "", 5000);
        assertTrue(inbox.hasFiles());
        inbox.lock();
        assertNull(inbox.issue(taken.get(0), LOCATION, "chapter.pdf", "application/pdf", PDF.length, "ready"));
        assertTrue(inbox.hasFiles());
        assertEquals(0, inbox.deliver(started, true).length());
        assertEquals(0, inbox.outstanding(A).length());
        assertTrue(inbox.take(B, false).isEmpty());
        var again = inbox.take(A, false);
        assertEquals(2, again.size());
        assertEquals(taken.get(0).id(), again.get(0).id());
        assertEquals(taken.get(0).locations(), again.get(0).locations());
        issue(again.get(0));
        assertEquals(1, inbox.deliver(answer(inbox, again), true).length());
        assertTrue(inbox.take(A, false).isEmpty());
        assertEquals(1, inbox.outstanding(A).length());
        // Once the web layer has a selection, a lock ends it.
        inbox.lock();
        assertFalse(inbox.hasFiles());
        assertTrue(inbox.take(A, false).isEmpty());
    }

    @Test public void anAnswerThatCannotBeHandedOverWaitsUnlessTheOwnerSignsOut() throws Exception {
        share(0);
        inbox.offer(A, "share", List.of(), "text/plain", 0, "A note", "", 3000);
        var taken = inbox.take(A, false);
        issue(taken.get(0));
        assertEquals(0, inbox.deliver(answer(inbox, taken), false).length());
        assertEquals(0, inbox.outstanding(A).length());
        var again = inbox.take(A, false);
        assertEquals(List.of("", "A note"), again.stream().map(ShareInbox.Batch::text).toList());
        inbox.clear();
        assertFalse(inbox.hasFiles());
        inbox.restore(again);
        assertTrue(inbox.take(A, false).isEmpty());
    }

    @Test public void clipDataMirrorsNeitherRepeatAFileNorCountAsDropped() {
        String denied = "content://docs.local/denied";
        List<String> asked = new java.util.ArrayList<>();
        assertEquals(List.of("denied", LOCATION), ShareFilePolicy.selection(
            List.of(denied, LOCATION, denied, LOCATION), address -> asked.add(address) && !denied.equals(address)));
        assertEquals(List.of(denied, LOCATION), asked);
        // Two entries without an address are two files that cannot be read.
        assertEquals(List.of("denied", "denied"),
            ShareFilePolicy.selection(java.util.Arrays.asList(null, null), address -> true));
        var six = ShareFilePolicy.selection(List.of("1", "2", "3", "4", "5", "6", "1", "6"), address -> true);
        inbox.offer(A, "share", six, "*/*", 0, "", "", 0);
        assertEquals(1, inbox.take(A, false).get(0).droppedCount());
    }

    @Test public void aClientWithoutFileIntakeGetsTheStreamsAsSent() {
        List<String> sent = List.of(LOCATION, LOCATION);
        inbox.offer("", "share", List.of("denied"), sent, "application/pdf", 0, "", "", 0);
        inbox.offer(B, "share", List.of(LOCATION), sent, "application/pdf", 0, "", "", 1);
        inbox.offer(A, "picker", List.of(LOCATION), "application/pdf", 0, "", "", 2);
        assertEquals(List.of(sent), inbox.takeStreams(A).stream().map(ShareInbox.Batch::streams).toList());
        assertTrue(inbox.takeStreams(A).isEmpty());
        assertEquals("picker", inbox.take(A, false).get(0).source());
    }

    @Test public void aCopiedFileKeepsTheTypeItsProviderReported() throws Exception {
        java.io.File dir = java.nio.file.Files.createTempDirectory("shared").toFile();
        try {
            byte[] csv = "date,amount\n1,2\n".getBytes(StandardCharsets.UTF_8);
            JSONObject file = ShareIntake.copy(dir, "statement.csv", "application/vnd.ms-excel", csv.length,
                () -> new ByteArrayInputStream(csv));
            assertEquals("statement.csv", file.getString("name"));
            assertEquals("application/vnd.ms-excel", file.getString("mime"));
            assertEquals(csv.length, file.getLong("size"));
            assertArrayEquals(csv, java.nio.file.Files.readAllBytes(java.nio.file.Path.of(file.getString("path"))));
            assertNull(ShareIntake.copy(dir, "page.svg", "image/svg+xml", 1, () -> { throw new AssertionError(); }));
            assertNull(ShareIntake.copy(dir, "book.pdf", "application/pdf", ShareIntake.MAX_BYTES + 1,
                () -> { throw new AssertionError(); }));
            assertNull(ShareIntake.copy(dir, "empty.pdf", null, 0, () -> new ByteArrayInputStream(new byte[0])));
            assertEquals(1, dir.list().length);
        } finally {
            for (java.io.File file : dir.listFiles()) file.delete();
            dir.delete();
        }
    }

    @Test public void rejectionsCarryOnlyStableCodesAndOverflowSurvivesRedelivery() throws Exception {
        inbox.offer(A, "share", List.of(LOCATION), "application/pdf", 3, "", "", 1);
        var batch = inbox.take(A, false).get(0);
        JSONObject large = inbox.issue(batch, "", "book.pdf", "application/pdf", ShareFilePolicy.MAX_BYTES + 1, "denied");
        JSONObject unknown = inbox.issue(batch, "", "other.xyz", "application/octet-stream", 10, "denied");
        JSONObject expired = inbox.issue(batch, "", "shared", "", 0, "expired");
        assertEquals("too_large", large.getString("reason"));
        assertEquals("unsupported_type", unknown.getString("reason"));
        JSONObject unreadable = inbox.issue(batch, "", "blocked.pdf", "application/pdf", 0, "denied");
        assertEquals("unreadable", unreadable.getString("reason"));
        assertFalse(expired.has("reason"));
        assertEquals("expired", expired.getString("accessState"));
        assertEquals(3, inbox.outstanding(A).getJSONObject(0).getInt("droppedCount"));
        assertNull(inbox.consume(A, large.getString("transientRef"), location -> { throw new AssertionError(); }));
    }

    @Test public void onlyCompleteLocalGetsCanRedeemTheReference() {
        String url = ShareIntakeAdapter.ENDPOINT;
        assertTrue(ShareIntakeAdapter.allowsRead(url, "GET", "valid-ref", false, false, Map.of()));
        assertFalse(ShareIntakeAdapter.allowsRead(url + "?ref=one", "GET", "one", false, false, Map.of()));
        assertFalse(ShareIntakeAdapter.allowsRead(url, "GET", "one", false, true, Map.of()));
        assertFalse(ShareIntakeAdapter.allowsRead(url, "GET", "one", true, false, Map.of()));
        assertFalse(ShareIntakeAdapter.allowsRead(url, "POST", "one", false, false, Map.of()));
        assertFalse(ShareIntakeAdapter.allowsRead(url, "GET", "one", false, false, Map.of("range", "bytes=0-1")));
        assertFalse(ShareIntakeAdapter.allowsRead(url, "GET", "one", false, false, Map.of("Origin", "https://other.invalid")));
        assertFalse(ShareIntakeAdapter.allowsRead(url, "GET", "one", false, false, Map.of("Sec-Fetch-Site", "cross-site")));
    }

    @Test public void wrongSessionAndMalformedAcknowledgmentsCannotDrainFiles() throws Exception {
        JSONObject options = new JSONObject().put("session", A).put("picker", true);
        assertFalse(ShareIntakeAdapter.picker(options));
        options.put("fileIntake", true);
        assertTrue(ShareIntakeAdapter.picker(options));
        assertTrue(ShareIntakeAdapter.permitted(options, A));
        assertFalse(ShareIntakeAdapter.permitted(options, B));
        assertFalse(ShareIntakeAdapter.permitted(options, ""));
        options.put("references", new JSONArray()
            .put(new JSONObject().put("transientRef", "one").put("disposition", "discarded"))
            .put(new JSONObject().put("transientRef", LOCATION).put("disposition", "consumed"))
            .put(new JSONObject().put("transientRef", "two").put("disposition", "other")));
        assertEquals(List.of("one"), ShareIntakeAdapter.acknowledged(options));
    }
}
