package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.os.Bundle;
import android.util.Log;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Random;

/** Runs the production image preparation through Android's actual decoder, EXIF parser and encoder. */
public final class AskShareImageInstrumentation extends Instrumentation {
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            AskShareIntentInstrumentation.run();
            removesExifAndAppliesOrientation();
            boundsTheSizeOfNoisyImages();
            result.putString(REPORT_KEY_STREAMRESULT, "A23_PASS Android share intents, JPEG bounds, EXIF and GPS removal\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString(REPORT_KEY_STREAMRESULT, "A23_FAIL " + Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void removesExifAndAppliesOrientation() throws Exception {
        File source = File.createTempFile("ask-share-exif", ".jpg", getTargetContext().getCacheDir());
        try {
            writeFixture(source, 2200, 1200, false);
            ExifInterface writer = new ExifInterface(source.getAbsolutePath());
            writer.setAttribute(ExifInterface.TAG_MAKE, "Fixture camera");
            writer.setAttribute(ExifInterface.TAG_USER_COMMENT, "Fixture comment");
            writer.setAttribute(ExifInterface.TAG_ORIENTATION, Integer.toString(ExifInterface.ORIENTATION_ROTATE_90));
            writer.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "37/1,25/1,19/1");
            writer.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N");
            writer.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "122/1,5/1,6/1");
            writer.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "W");
            writer.saveAttributes();

            ExifInterface original = new ExifInterface(source.getAbsolutePath());
            float[] coordinates = new float[2];
            require("Fixture camera".equals(original.getAttribute(ExifInterface.TAG_MAKE)), "Input has camera EXIF");
            require(original.getLatLong(coordinates), "Input has real GPS EXIF");
            require(original.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) == ExifInterface.ORIENTATION_ROTATE_90,
                "Input has EXIF orientation");

            byte[] prepared = prepare(source);
            BitmapFactory.Options dimensions = requireBoundedJpeg(prepared);
            require(dimensions.outWidth < dimensions.outHeight, "EXIF orientation must be applied to JPEG pixels");
            ExifInterface output = new ExifInterface(new ByteArrayInputStream(prepared));
            require(output.getAttribute(ExifInterface.TAG_MAKE) == null, "Camera EXIF leaked");
            require(output.getAttribute(ExifInterface.TAG_USER_COMMENT) == null, "EXIF comment leaked");
            require(!output.getLatLong(coordinates), "GPS EXIF leaked");
            require(AskShareJpeg.withoutApp1(prepared) == prepared, "Prepared bitmap has APP1 metadata");
        } finally {
            source.delete();
        }
    }

    private void boundsTheSizeOfNoisyImages() throws Exception {
        File source = File.createTempFile("ask-share-noise", ".jpg", getTargetContext().getCacheDir());
        try {
            writeFixture(source, 1600, 1600, true);
            require(source.length() > AskShareImage.MAX_JPEG_BYTES, "Fixture must start above the JPEG byte limit");
            requireBoundedJpeg(prepare(source));
        } finally {
            source.delete();
        }
    }

    private static byte[] prepare(File source) throws Exception {
        try (FileInputStream input = new FileInputStream(source)) {
            return AskShareImage.prepare(input);
        }
    }

    private static BitmapFactory.Options requireBoundedJpeg(byte[] jpeg) {
        BitmapFactory.Options dimensions = new BitmapFactory.Options();
        dimensions.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, dimensions);
        require("image/jpeg".equals(dimensions.outMimeType), "Output must be a JPEG");
        require(dimensions.outWidth > 0 && dimensions.outWidth <= 1600, "Output must fit the width limit");
        require(dimensions.outHeight > 0 && dimensions.outHeight <= 1600, "Output must fit the height limit");
        require(jpeg.length <= 1_000_000, "Output must fit the byte limit");
        return dimensions;
    }

    private static void writeFixture(File file, int width, int height, boolean noisy) throws Exception {
        Bitmap pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try (FileOutputStream output = new FileOutputStream(file)) {
            if (noisy) {
                Random noise = new Random(23);
                int[] row = new int[width];
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) row[x] = noise.nextInt() | 0xff000000;
                    pixels.setPixels(row, 0, width, 0, y, width, 1);
                }
            } else {
                pixels.eraseColor(0xff126d41);
            }
            require(pixels.compress(Bitmap.CompressFormat.JPEG, 100, output), "Could not create fixture JPEG");
        } finally {
            pixels.recycle();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
