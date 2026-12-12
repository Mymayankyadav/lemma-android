package io.github.mymayankyadav.lemma;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import androidx.annotation.RequiresApi;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * A picture in MediaStore, the kind of item a gallery or file app shares. MediaStore records a read grant for whoever
 * the share names, which is what Ask Claude requires (A23). The app's own FileProvider never records one for the app
 * itself, so a share of a file in Lemma's cache cannot stand in for another app's share (lemma-android #59).
 */
@RequiresApi(Build.VERSION_CODES.Q)
final class GrantedImageFixture {
    private GrantedImageFixture() {}

    static Uri insert(Context context, String mimeType, byte[] bytes) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        var values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME,
            "lemma-fixture-" + System.nanoTime() + ("image/png".equals(mimeType) ? ".png" : ".jpg"));
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Lemma fixtures");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri item = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (item == null) throw new IOException("MediaStore refused the fixture picture");
        try {
            try (OutputStream output = resolver.openOutputStream(item)) {
                if (output == null) throw new IOException("MediaStore gave no stream for the fixture picture");
                output.write(bytes);
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(item, values, null, null) != 1) throw new IOException("MediaStore kept the picture pending");
            return item;
        } catch (IOException | RuntimeException failure) {
            delete(context, item);
            throw failure;
        }
    }

    static void delete(Context context, Uri item) {
        if (item != null) context.getContentResolver().delete(item, null, null);
    }

    /** A small picture with one red pixel, so a decoder that drops the image data cannot pass as a blank one. */
    static byte[] encode(Bitmap.CompressFormat format) {
        Bitmap pixels = Bitmap.createBitmap(24, 15, Bitmap.Config.ARGB_8888);
        try {
            pixels.eraseColor(0xff187c52);
            pixels.setPixel(4, 7, 0xffd33426);
            var output = new ByteArrayOutputStream();
            if (!pixels.compress(format, 100, output)) throw new AssertionError("Could not encode the fixture picture");
            return output.toByteArray();
        } finally {
            pixels.recycle();
        }
    }
}
