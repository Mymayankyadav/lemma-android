package io.github.mymayankyadav.lemma;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;

/** Prepares an image for the draft in memory. The input stream and its metadata stay out of the draft. */
final class AskShareImage {
    static final int MAX_EDGE_PX = 1600;
    static final int MAX_JPEG_BYTES = 1_000_000;
    private static final int MAX_INPUT_BYTES = 10_000_000;

    private AskShareImage() {}

    static byte[] prepare(InputStream input) throws IOException {
        byte[] original = readBounded(input);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(original, 0, original.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0 || options.outMimeType == null
                || !options.outMimeType.startsWith("image/")) {
            throw new IOException("Unreadable shared image");
        }

        int sourceEdge = Math.max(options.outWidth, options.outHeight);
        int sample = 1;
        while ((long) sourceEdge > (long) MAX_EDGE_PX * sample) sample *= 2;
        options.inSampleSize = sample;
        options.inJustDecodeBounds = false;
        Bitmap decoded = BitmapFactory.decodeByteArray(original, 0, original.length, options);
        if (decoded == null) throw new IOException("Unreadable shared image");

        Bitmap pixels = decoded;
        try {
            Matrix orientation = orientation(original);
            if (!orientation.isIdentity()) {
                pixels = Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(), decoded.getHeight(), orientation, true);
                if (pixels != decoded) decoded.recycle();
            }
            int edge = Math.max(pixels.getWidth(), pixels.getHeight());
            if (edge > MAX_EDGE_PX) pixels = scale(pixels, MAX_EDGE_PX);

            ByteArrayOutputStream output = new ByteArrayOutputStream();
            for (;;) {
                for (int quality : new int[] {92, 82, 72, 60}) {
                    output.reset();
                    if (!pixels.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                        throw new IOException("Could not encode shared image");
                    }
                    if (output.size() <= MAX_JPEG_BYTES) return AskShareJpeg.withoutApp1(output.toByteArray());
                }
                edge = Math.max(pixels.getWidth(), pixels.getHeight());
                if (edge <= 1) throw new IOException("Could not fit the shared image");
                pixels = scale(pixels, edge * 3 / 4);
            }
        } finally {
            pixels.recycle();
        }
    }

    private static byte[] readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            if (count > MAX_INPUT_BYTES - output.size()) throw new IOException("Shared image exceeds input size limit");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static Bitmap scale(Bitmap pixels, int edge) {
        float ratio = (float) edge / Math.max(pixels.getWidth(), pixels.getHeight());
        int width = Math.max(1, Math.round(pixels.getWidth() * ratio));
        int height = Math.max(1, Math.round(pixels.getHeight() * ratio));
        Bitmap smaller = Bitmap.createScaledBitmap(pixels, width, height, true);
        if (smaller != pixels) pixels.recycle();
        return smaller;
    }

    private static Matrix orientation(byte[] original) {
        Matrix matrix = new Matrix();
        try {
            int value = new ExifInterface(new ByteArrayInputStream(original))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            switch (value) {
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1, 1);
                case ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180);
                case ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1, -1);
                case ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.setRotate(90);
                    matrix.postScale(-1, 1);
                }
                case ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90);
                case ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.setRotate(-90);
                    matrix.postScale(-1, 1);
                }
                case ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90);
                default -> { }
            }
        } catch (IOException unsupportedMetadata) {
            // The pixels may be decodable even when the format has no readable EXIF.
        }
        return matrix;
    }
}
