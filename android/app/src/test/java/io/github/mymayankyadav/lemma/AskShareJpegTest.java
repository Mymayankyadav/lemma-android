package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

public final class AskShareJpegTest {
    @Test public void removesFullExifAndGpsSegmentsWithoutChangingTheEncodedImage() throws Exception {
        byte[] baseline = Files.readAllBytes(Path.of(System.getProperty("lemma.checkout"),
            "tests", "android", "fixtures", "a23-baseline.jpg"));

        ByteArrayOutputStream annotated = new ByteArrayOutputStream();
        annotated.write(baseline, 0, 2);
        writeApp1(annotated, exifWithGps());
        writeApp1(annotated, "http://ns.adobe.com/xap/1.0/\0fixture".getBytes(StandardCharsets.US_ASCII));
        annotated.write(baseline, 2, baseline.length - 2);

        byte[] jpeg = AskShareJpeg.withoutApp1(annotated.toByteArray());
        assertArrayEquals(baseline, jpeg);
        assertSame(jpeg, AskShareJpeg.withoutApp1(jpeg));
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
