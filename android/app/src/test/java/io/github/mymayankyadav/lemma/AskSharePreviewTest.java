package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.Test;

public final class AskSharePreviewTest {
    private record Request(String text, byte[] jpeg, BooleanSupplier current, Consumer<Boolean> delivered) {}

    private static final class Companion implements AskSharePreview.Companion {
        final List<Request> requests = new ArrayList<>();
        @Override public void openHandoff(String text, byte[] jpeg, BooleanSupplier current, Consumer<Boolean> delivered) {
            requests.add(new Request(text, jpeg, current, delivered));
        }
    }

    @Test public void preparingPreviewAndDismissingNeverOpenTheCompanion() {
        Companion companion = new Companion();
        AskSharePreview preview = new AskSharePreview(companion);
        AskSharePreview.Attachment attachment = new AskSharePreview.Attachment("Caption", new byte[] {1, 2, 3});

        preview.show(attachment);
        assertSame(attachment, preview.attachment());
        assertTrue(companion.requests.isEmpty());
        preview.dismiss();
        assertNull(preview.attachment());
        assertFalse(preview.ownerContinues(ignored -> { throw new AssertionError("No request exists"); }));
        assertTrue(companion.requests.isEmpty());
    }

    @Test public void ownerContinuationRetainsTheExactPreviewUntilSuccessfulDeliveryOnce() {
        Companion companion = new Companion();
        AskSharePreview preview = new AskSharePreview(companion);
        byte[] source = {1, 2, 3};
        AskSharePreview.Attachment attachment = new AskSharePreview.Attachment(" Caption\n", source);
        preview.show(attachment);
        source[0] = 9;
        byte[] displayedJpeg = preview.attachment().jpeg();
        preview.attachment().jpeg()[0] = 8;
        List<Boolean> completed = new ArrayList<>();

        assertTrue(preview.ownerContinues(completed::add));
        assertSame(attachment, preview.attachment());
        assertTrue(completed.isEmpty());
        assertFalse(preview.ownerContinues(completed::add));
        assertEquals(1, companion.requests.size());
        Request request = companion.requests.get(0);
        assertTrue(request.current().getAsBoolean());
        assertEquals(" Caption\n", request.text());
        assertArrayEquals(new byte[] {1, 2, 3}, displayedJpeg);
        assertArrayEquals(displayedJpeg, request.jpeg());

        request.delivered().accept(true);
        request.delivered().accept(true);
        assertEquals(List.of(true), completed);
        assertNull(preview.attachment());
        assertFalse(request.current().getAsBoolean());
        assertFalse(preview.ownerContinues(completed::add));
    }

    @Test public void unavailableCompanionRetainsPreviewForOwnerDismissal() {
        AskSharePreview preview = new AskSharePreview((text, jpeg, current, delivered) -> delivered.accept(false));
        AskSharePreview.Attachment attachment = new AskSharePreview.Attachment("Caption", null);
        preview.show(attachment);

        List<Boolean> completed = new ArrayList<>();
        assertTrue(preview.ownerContinues(completed::add));
        assertEquals(List.of(false), completed);
        assertSame(attachment, preview.attachment());
        preview.dismiss();
        assertNull(preview.attachment());
    }

    @Test public void lateCompanionRefusalKeepsTheExactDraft() {
        Companion companion = new Companion();
        AskSharePreview preview = new AskSharePreview(companion);
        AskSharePreview.Attachment attachment = new AskSharePreview.Attachment("Caption", new byte[] {4, 5, 6});
        preview.show(attachment);
        List<Boolean> completed = new ArrayList<>();
        preview.ownerContinues(completed::add);
        Request request = companion.requests.get(0);
        request.jpeg()[0] = 9;

        request.delivered().accept(false);
        assertEquals(List.of(false), completed);
        assertSame(attachment, preview.attachment());
        assertArrayEquals(new byte[] {4, 5, 6}, preview.attachment().jpeg());
        assertFalse(request.current().getAsBoolean());
    }

    @Test public void expiredDeliveryRetainsPreviewAndAllowsAnExplicitRetry() {
        Companion companion = new Companion();
        AskSharePreview preview = new AskSharePreview(companion);
        AskSharePreview.Attachment attachment = new AskSharePreview.Attachment("Caption", new byte[] {1, 2, 3});
        preview.show(attachment);
        List<Boolean> completed = new ArrayList<>();
        preview.ownerContinues(completed::add);
        Request expired = companion.requests.get(0);
        // The host's 10-second request expiry completes delivery with false, without discarding the draft.
        expired.delivered().accept(false);
        assertSame(attachment, preview.attachment());
        assertEquals(List.of(false), completed);

        assertTrue(preview.ownerContinues(completed::add));
        Request retry = companion.requests.get(1);
        expired.delivered().accept(true);
        assertSame(attachment, preview.attachment());
        assertTrue(retry.current().getAsBoolean());
        assertArrayEquals(attachment.jpeg(), retry.jpeg());
        retry.delivered().accept(true);
        assertEquals(List.of(false, true), completed);
        assertNull(preview.attachment());
    }

    @Test public void dismissalOrReplacementRevokesPendingDelivery() {
        Companion companion = new Companion();
        AskSharePreview preview = new AskSharePreview(companion);
        preview.show(new AskSharePreview.Attachment("First", null));
        List<Boolean> completed = new ArrayList<>();
        preview.ownerContinues(completed::add);
        Request first = companion.requests.get(0);
        preview.dismiss();
        assertFalse(first.current().getAsBoolean());
        AskSharePreview.Attachment replacement = new AskSharePreview.Attachment("Second", null);
        preview.show(replacement);
        first.delivered().accept(true);
        assertSame(replacement, preview.attachment());
        assertTrue(completed.isEmpty());
    }

    @Test public void launchExceptionKeepsThePreparedAttachment() {
        AskSharePreview preview = new AskSharePreview((text, jpeg, current, delivered) -> {
            throw new IllegalStateException("Launch refused");
        });
        AskSharePreview.Attachment attachment = new AskSharePreview.Attachment("Caption", null);
        preview.show(attachment);
        List<Boolean> completed = new ArrayList<>();
        assertTrue(preview.ownerContinues(completed::add));
        assertSame(attachment, preview.attachment());
        assertEquals(List.of(false), completed);
    }
}
