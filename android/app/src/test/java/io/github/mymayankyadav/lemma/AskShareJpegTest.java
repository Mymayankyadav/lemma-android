package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import javax.imageio.ImageIO;
import org.junit.Test;

public final class AskShareJpegTest {
    @Test public void removesFullExifAndGpsSegmentsWithoutChangingTheEncodedImage() throws Exception {
        BufferedImage pixels = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        pixels.setRGB(5, 9, 0xff00ff00);
        ByteArrayOutputStream original = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(pixels, "jpeg", original));
        byte[] baseline = original.toByteArray();

        ByteArrayOutputStream annotated = new ByteArrayOutputStream();
        annotated.write(baseline, 0, 2);
        writeApp1(annotated, exifWithGps());
        writeApp1(annotated, "http://ns.adobe.com/xap/1.0/\0fixture".getBytes(StandardCharsets.US_ASCII));
        annotated.write(baseline, 2, baseline.length - 2);

        byte[] jpeg = AskShareJpeg.withoutApp1(annotated.toByteArray());
        assertArrayEquals(baseline, jpeg);
        assertSame(jpeg, AskShareJpeg.withoutApp1(jpeg));
        BufferedImage preview = ImageIO.read(new ByteArrayInputStream(jpeg));
        assertEquals(64, preview.getWidth());
        assertEquals(48, preview.getHeight());
    }

    @Test public void rejectsTruncatedApp1BeforeImageData() {
        byte[] malformed = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe1, 0, 16, 'E', 'x', 'i', 'f'};
        assertThrows(IllegalArgumentException.class, () -> AskShareJpeg.withoutApp1(malformed));
    }

    private static void writeApp1(ByteArrayOutputStream target, byte[] data) {
        int length = data.length + 2;
        target.write(0xff);
        target.write(0xe1);
        target.write(length >>> 8);
        target.write(length & 0xff);
        target.writeBytes(data);
    }

    private static byte[] exifWithGps() {
        ByteArrayOutputStream segment = new ByteArrayOutputStream();
        segment.writeBytes(new byte[] {'E', 'x', 'i', 'f', 0, 0});
        ByteBuffer tiff = ByteBuffer.allocate(148).order(ByteOrder.LITTLE_ENDIAN);
        tiff.putShort((short) 0x4949).putShort((short) 42).putInt(8);
        tiff.putShort((short) 2);
        entry(tiff, 0x010f, 2, 8, 38); // Fixture camera make string.
        entry(tiff, 0x8825, 4, 1, 46); // GPS IFD.
        tiff.putInt(0);
        tiff.put("Fixture\0".getBytes(StandardCharsets.US_ASCII));
        tiff.putShort((short) 4);
        entry(tiff, 1, 2, 2, 'N');
        entry(tiff, 2, 5, 3, 100);
        entry(tiff, 3, 2, 2, 'W');
        entry(tiff, 4, 5, 3, 124);
        tiff.putInt(0);
        for (int component : new int[] {37, 25, 19, 122, 5, 6}) tiff.putInt(component).putInt(1);
        segment.writeBytes(tiff.array());
        return segment.toByteArray();
    }

    private static void entry(ByteBuffer tiff, int tag, int type, int count, int value) {
        tiff.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }
}
