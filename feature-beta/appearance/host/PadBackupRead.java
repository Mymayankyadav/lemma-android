package io.github.mymayankyadav.lemma.canary;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Reads one provider-selected, bounded UTF-8 Pad backup. Core owns its JSON grammar. */
final class PadBackupRead {
    static final String MIME = "application/json";

    private PadBackupRead() {}

    static String read(ContentResolver resolver, Uri uri, CancellationSignal cancel) {
        try {
            cancel.throwIfCanceled();
            if (!MIME.equals(resolver.getType(uri))) return null;
            ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, "r", cancel);
            if (descriptor == null) return null;
            try (var input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
                var stat = Os.fstat(descriptor.getFileDescriptor());
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size < 1 || stat.st_size > PadSavePayload.MAX_BYTES) return null;
                var bytes = new ByteArrayOutputStream((int) stat.st_size);
                byte[] chunk = new byte[16_384];
                while (true) {
                    cancel.throwIfCanceled();
                    int available = PadSavePayload.MAX_BYTES - bytes.size() + 1;
                    int count = input.read(chunk, 0, Math.min(chunk.length, available));
                    if (count == -1) break;
                    if (count >= available) return null;
                    bytes.write(chunk, 0, count);
                }
                if (bytes.size() != stat.st_size) return null;
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
            }
        } catch (IOException | ErrnoException | RuntimeException unavailable) {
            return null;
        }
    }
}
