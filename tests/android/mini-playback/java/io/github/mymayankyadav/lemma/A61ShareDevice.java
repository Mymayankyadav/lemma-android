package io.github.mymayankyadav.lemma;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Process;
import androidx.annotation.RequiresApi;
import java.util.Arrays;

/** An external MediaStore stream must remain readable after the forwarding Activity has disappeared. */
@RequiresApi(Build.VERSION_CODES.Q)
final class A61ShareDevice {
    private A61ShareDevice() {}

    static void run(MiniPlaybackInstrumentation test) throws Exception {
        var context = test.getTargetContext();
        byte[] fixture = GrantedImageFixture.encode(Bitmap.CompressFormat.PNG);
        var image = GrantedImageFixture.insert(context, "image/png", fixture);
        var monitor = test.addMonitor(MainActivity.class.getName(), null, false);
        try {
            var target = context.getPackageName() + "/" + LemmaEntrance.class.getName();
            test.shell("am start -a android.intent.action.SEND -t image/png -d " + image
                    + " --eu android.intent.extra.STREAM " + image + " --grant-read-uri-permission -n " + target);
            var window = test.waitForMonitorWithTimeout(monitor, 15_000);
            if (!(window instanceof MainActivity main)) throw new AssertionError("Share did not reach MainActivity");
            test.await("The workspace did not receive focus", () -> main.hasWindowFocus() ? true : null);
            test.waitForIdleSync();
            Intent intent = main.getIntent();
            if (!Intent.ACTION_SEND.equals(intent.getAction()) || intent.getClipData() == null
                    || !image.equals(intent.getClipData().getItemAt(0).getUri())
                    || (intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0
                    || (intent.getFlags() & (Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)) != 0
                    || context.checkUriPermission(image, Process.myPid(), Process.myUid(),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                throw new AssertionError("Missing or excessive share grant");
            }
            try (var stream = context.getContentResolver().openInputStream(image)) {
                if (stream == null || !Arrays.equals(fixture, stream.readAllBytes())) {
                    throw new AssertionError("Granted file did not survive the handoff");
                }
            }
        } finally {
            test.removeMonitor(monitor);
            GrantedImageFixture.delete(context, image);
        }
    }
}
