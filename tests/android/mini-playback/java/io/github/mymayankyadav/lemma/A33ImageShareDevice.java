package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.RequiresApi;
import androidx.core.content.FileProvider;
import io.github.mymayankyadav.lemma.browser.BrowserEntry;
import java.io.File;
import java.io.FileOutputStream;
import java.util.function.Predicate;

/**
 * lemma-android #59. The v12 walk shared its PNG and JPEG to Ask Claude from the shell as a file in Lemma's own cache,
 * served by Lemma's own FileProvider. Android records no read grant when the receiver already owns the provider, so Ask
 * Claude refused both with "This image could not be prepared." That refusal is A23's guard: Ask Claude reads only an
 * image its sender granted, so another app cannot make it read Lemma's private files. It stays.
 *
 * <p>Both sides are shared from the shell, as the walk shares: a PNG and a JPEG that their sender grants (MediaStore
 * items, as a gallery or file app shares them) reach the preview and Continue; the walk's ungranted URI is refused.
 */
@RequiresApi(Build.VERSION_CODES.Q)
final class A33ImageShareDevice {
    private A33ImageShareDevice() {}

    static void run(MiniPlaybackInstrumentation test) throws Exception {
        Context context = test.getTargetContext();
        require(BrowserEntry.isAvailable(context), "Ask Claude needs the Canary browser build");
        sharesAGrantedPicture(test, "image/png", Bitmap.CompressFormat.PNG);
        sharesAGrantedPicture(test, "image/jpeg", Bitmap.CompressFormat.JPEG);
        refusesTheWalksUngrantedPicture(test);
    }

    private static void sharesAGrantedPicture(MiniPlaybackInstrumentation test, String mimeType,
            Bitmap.CompressFormat format) throws Exception {
        Context context = test.getTargetContext();
        Uri item = GrantedImageFixture.insert(context, mimeType, GrantedImageFixture.encode(format));
        AskClaudeShareActivity share = null;
        try {
            // The URI as the intent's data as well, so the shell's --grant-read-uri-permission grants it.
            share = shareFromTheShell(test, mimeType, item, true);
            require(granted(context, item), "MediaStore recorded no read grant for the shared " + mimeType);
            Object settled = settle(test, share);
            require(settled instanceof AskSharePreview.Attachment,
                "A " + mimeType + " shared with its read grant was refused (#59): " + settled);
            byte[] jpeg = ((AskSharePreview.Attachment) settled).jpeg();
            require(jpeg != null && jpeg.length > 2 && jpeg[0] == (byte) 0xff && jpeg[1] == (byte) 0xd8,
                "Expected a prepared JPEG for the shared " + mimeType);
            AskClaudeShareActivity shown = share;
            test.ui(() -> {
                View root = shown.getWindow().getDecorView();
                String description = shown.getString(R.string.ask_claude_image_preview);
                require(find(root, ImageView.class, view -> view.isShown() && view.getDrawable() != null
                    && view.getContentDescription() != null && description.contentEquals(view.getContentDescription())) != null,
                    "The " + mimeType + " preview was not shown");
                String label = shown.getString(R.string.ask_claude_continue);
                require(find(root, Button.class, view -> view.isShown() && view.isEnabled()
                    && label.contentEquals(view.getText())) != null, "Continue was not offered for the " + mimeType);
                return null;
            });
        } finally {
            close(test, share);
            GrantedImageFixture.delete(context, item);
        }
    }

    private static void refusesTheWalksUngrantedPicture(MiniPlaybackInstrumentation test) throws Exception {
        Context context = test.getTargetContext();
        File walk = new File(new File(context.getCacheDir(), "walk"), "a33-ungranted.png");
        require(walk.getParentFile().isDirectory() || walk.getParentFile().mkdirs(), "Could not make the walk folder");
        try (var output = new FileOutputStream(walk)) {
            output.write(GrantedImageFixture.encode(Bitmap.CompressFormat.PNG));
        }
        // content://<package>.fileprovider/cache/walk/…, exactly as scripts/ci/phone-walk.mjs shares it.
        Uri own = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", walk);
        AskClaudeShareActivity share = null;
        try {
            share = shareFromTheShell(test, "image/png", own, false);
            require(!granted(context, own), "Lemma's own FileProvider recorded a grant for Lemma");
            String refused = share.getString(R.string.ask_claude_image_unavailable);
            require(refused.equals(settle(test, share)), "An image its sender never granted reached the preview");
        } finally {
            close(test, share);
            walk.delete();
        }
    }

    /** Shares as scripts/ci/phone-walk.mjs does: `am start` from the shell, with the read-grant flag. */
    private static AskClaudeShareActivity shareFromTheShell(MiniPlaybackInstrumentation test, String mimeType, Uri image,
            boolean asData) throws Exception {
        Context context = test.getTargetContext();
        String component = context.getPackageName() + "/" + AskClaudeShareActivity.class.getName();
        Instrumentation.ActivityMonitor monitor = test.addMonitor(AskClaudeShareActivity.class.getName(), null, false);
        try {
            String output = test.shell("am start -a android.intent.action.SEND -t " + mimeType
                + (asData ? " -d " + image : "") + " --eu android.intent.extra.STREAM " + image
                + " --grant-read-uri-permission -n " + component);
            Activity started = test.waitForMonitorWithTimeout(monitor, 15_000);
            require(started instanceof AskClaudeShareActivity, "The shell share did not open Ask Claude: " + output.trim());
            return (AskClaudeShareActivity) started;
        } finally {
            test.removeMonitor(monitor);
        }
    }

    /** The prepared attachment, or the refusal Ask Claude shows. */
    private static Object settle(MiniPlaybackInstrumentation test, AskClaudeShareActivity share) {
        String refused = share.getString(R.string.ask_claude_image_unavailable);
        return test.await("Ask Claude neither prepared nor refused the shared picture", () -> {
            Object prepared = share.onRetainNonConfigurationInstance();
            if (prepared != null) return prepared;
            return find(share.getWindow().getDecorView(), TextView.class,
                view -> view.isShown() && refused.contentEquals(view.getText())) == null ? null : refused;
        });
    }

    /** The check Ask Claude makes before it reads a shared image. */
    private static boolean granted(Context context, Uri image) {
        return context.checkUriPermission(image, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    private static void close(MiniPlaybackInstrumentation test, Activity activity) {
        if (activity == null) return;
        test.ui(() -> {
            if (!activity.isFinishing()) activity.finish();
            return null;
        });
        test.await("Ask Claude stayed open after the check", () -> activity.isDestroyed() ? true : null);
    }

    private static <T extends View> T find(View view, Class<T> type, Predicate<T> matches) {
        if (type.isInstance(view) && matches.test(type.cast(view))) return type.cast(view);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T found = find(group.getChildAt(i), type, matches);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
