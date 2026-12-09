package io.github.mymayankyadav.lemma;

import java.io.ByteArrayOutputStream;

/** Drops APP1 (including every EXIF and XMP segment) from the encoder's baseline JPEG. */
final class AskShareJpeg {
    private AskShareJpeg() {}

    static byte[] withoutApp1(byte[] jpeg) {
        if (jpeg.length < 4 || (jpeg[0] & 0xff) != 0xff || (jpeg[1] & 0xff) != 0xd8) {
            throw new IllegalArgumentException("Missing JPEG header");
        }

        ByteArrayOutputStream cleaned = null;
        int retainedFrom = 0;
        int offset = 2;
        while (offset + 3 < jpeg.length && (jpeg[offset] & 0xff) == 0xff) {
            int markerStart = offset;
            int marker = jpeg[++offset] & 0xff;
            if (marker == 0xff) continue;
            offset++;
            if (marker == 0xda) { // Bitmap's fresh, baseline JPEG has one image scan.
                if (cleaned == null) return jpeg;
                cleaned.write(jpeg, retainedFrom, jpeg.length - retainedFrom);
                return cleaned.toByteArray();
            }

            int length = ((jpeg[offset] & 0xff) << 8) | (jpeg[offset + 1] & 0xff);
            if (length < 2 || length > jpeg.length - offset) break;
            offset += length;
            if (marker == 0xe1) {
                if (cleaned == null) cleaned = new ByteArrayOutputStream(jpeg.length);
                cleaned.write(jpeg, retainedFrom, markerStart - retainedFrom);
                retainedFrom = offset;
            }
        }
        throw new IllegalArgumentException("Invalid JPEG segments");
    }
}
