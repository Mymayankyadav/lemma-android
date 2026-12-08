package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class AskSharePreviewTest {
    @Test public void preparingPreviewAndDismissingNeverOpenTheCompanion() {
        List<AskSharePreview.Attachment> opened = new ArrayList<>();
        AskSharePreview preview = new AskSharePreview((text, jpeg) -> opened.add(new AskSharePreview.Attachment(text, jpeg)));
        AskSharePreview.Attachment attachment = new AskSharePreview.Attachment("Caption", new byte[] {1, 2, 3});

        preview.show(attachment);
        assertSame(attachment, preview.attachment());
        assertTrue(opened.isEmpty());
        preview.dismiss();
        assertNull(preview.attachment());
        assertFalse(preview.ownerContinues());
        assertTrue(opened.isEmpty());
    }

    @Test public void ownerContinuationHandsOffTheExactPreviewOnce() {
        List<AskSharePreview.Attachment> opened = new ArrayList<>();
        AskSharePreview preview = new AskSharePreview((text, jpeg) -> opened.add(new AskSharePreview.Attachment(text, jpeg)));
        byte[] source = {1, 2, 3};
        preview.show(new AskSharePreview.Attachment(" Caption\n", source));
        source[0] = 9;
        byte[] displayedJpeg = preview.attachment().jpeg();
        preview.attachment().jpeg()[0] = 8;
        assertTrue(opened.isEmpty());

        assertTrue(preview.ownerContinues());
        assertEquals(1, opened.size());
        assertEquals(" Caption\n", opened.get(0).text());
        assertArrayEquals(new byte[] {1, 2, 3}, displayedJpeg);
        assertArrayEquals(displayedJpeg, opened.get(0).jpeg());
        assertFalse(preview.ownerContinues());
        assertEquals(1, opened.size());
    }

    @Test public void unavailableCompanionRetainsPreviewForOwnerDismissal() {
        AskSharePreview preview = new AskSharePreview((text, jpeg) -> false);
        AskSharePreview.Attachment attachment = new AskSharePreview.Attachment("Caption", null);
        preview.show(attachment);

        assertFalse(preview.ownerContinues());
        assertSame(attachment, preview.attachment());
        preview.dismiss();
        assertNull(preview.attachment());
    }
}
