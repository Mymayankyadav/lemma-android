package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.core.content.FileProvider;
import io.github.mymayankyadav.lemma.browser.A23BrowserKitAdapter;
import io.github.mymayankyadav.lemma.browser.BrowserActivity;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/** Exercise the real share Activity, then inspect the argument array at the actual reflective Kit call. */
final class A27PhotoShareDevice {
    private static final String CAPTION = " A∩B  +  α\nsecond line ";
    private static final String SHELL = "org.lemma.browser.shell.ManualTabView";
    private static final String DEFAULT_PAGE = "https://mymayankyadav.github.io/lemma/privacy.html";
    private static final String DEFAULT_TITLE = "Privacy · Lemma";

    static void run(MiniPlaybackInstrumentation test, boolean requireDelivery, Bundle options) throws Exception {
        var context = test.getTargetContext();
        String page = options.getString("fixtureUrl", DEFAULT_PAGE);
        String pageTitle = options.getString("fixtureTitle", DEFAULT_TITLE);
        Class<?> shellType = Class.forName(SHELL);
        Method kit = handoffMethod(shellType);
        require((kit != null) == requireDelivery, requireDelivery
            ? "Strict delivery requires a Kit with openCompanionHandoff(String, byte[])"
            : "The unavailable-preview fixture requires a Kit without the B41 entry");
        var source = File.createTempFile("a27-preview-", ".png", context.getCacheDir());
        BrowserActivity browser = null;
        AskClaudeShareActivity share = null;
        try {
            writePhoto(source);
            // B41 requires an eligible HTTPS Personal page. Older Kits refuse before launching the browser.
            if (requireDelivery) {
                Uri uri = Uri.parse(page);
                require("https".equals(uri.getScheme()) && uri.getHost() != null && !pageTitle.isEmpty(),
                    "Use a titled HTTPS fixture for B41");
                browser = (BrowserActivity) test.startActivitySync(new Intent(Intent.ACTION_VIEW, uri)
                    .setClass(context, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            BrowserActivity full = browser;
            View shell = full == null ? null : awaitEligibleTab(test, full, shellType, page, pageTitle);
            var uri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", source);
            var incoming = new Intent(Intent.ACTION_SEND).setClass(context, AskClaudeShareActivity.class)
                .setType("image/png").putExtra(Intent.EXTRA_TEXT, CAPTION).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            incoming.setClipData(ClipData.newRawUri("A27 test image", uri));
            var previewActivity = (AskClaudeShareActivity) test.startActivitySync(incoming);
            share = previewActivity;
            var shown = test.await("Photo was not prepared", () ->
                (AskSharePreview.Attachment) previewActivity.onRetainNonConfigurationInstance());
            byte[] jpeg = shown.jpeg();
            require(CAPTION.equals(shown.text()) && jpeg != null && jpeg.length > 2
                && jpeg[0] == (byte) 0xff && jpeg[1] == (byte) 0xd8, "Expected the caption and a prepared JPEG");
            test.ui(() -> {
                var root = previewActivity.getWindow().getDecorView();
                require(find(root, TextView.class, v -> shown.text().contentEquals(v.getText()) && v.isShown()) != null,
                    "Prepared caption was not displayed");
                require(find(root, ImageView.class, v -> v.getDrawable() != null && v.isShown()) != null,
                    "Prepared image was not displayed");
                var button = find(root, Button.class, v -> previewActivity.getText(R.string.ask_claude_continue)
                    .toString().contentEquals(v.getText()) && v.isShown());
                require(button != null && button.performClick(), "Owner could not continue the share");
                return null;
            });

            if (kit == null) {
                test.await("Missing Kit method must leave the actual preview available", () -> {
                    var root = previewActivity.getWindow().getDecorView();
                    String message = previewActivity.getString(R.string.ask_claude_companion_unavailable);
                    return find(root, TextView.class, v -> message.contentEquals(v.getText()) && v.isShown());
                });
                require(test.ui(previewActivity::onRetainNonConfigurationInstance) == shown
                    && Arrays.equals(jpeg, shown.jpeg()), "Refusal changed the preview");
                return;
            }
            int composeId = context.getResources().getIdentifier("companion_compose", "id", context.getPackageName());
            int photoId = context.getResources().getIdentifier("companion_photo_thumbnail", "id", context.getPackageName());
            require(composeId != 0 && photoId != 0, "Installed Kit lacks the B41 composer or photo thumbnail");
            test.await("B41 needs a signed-in owner transport and an allowed Personal page to open the draft", () -> {
                EditText compose = full.findViewById(composeId);
                ImageView photo = full.findViewById(photoId);
                return previewActivity.isFinishing() && full.hasWindowFocus() && compose != null && compose.isShown()
                    && shown.text().contentEquals(compose.getText()) && photo != null && photo.isShown()
                    && photo.getDrawable() != null ? true : null;
            });
            Object wrapper = test.ui(shell::getParent);
            Method back = wrapper.getClass().getMethod("back");
            require(Boolean.TRUE.equals(test.ui(() -> invoke(back, wrapper))), "Could not close the first Kit draft");

            // The Kit may encode a staged photo again. Check the actual invocation arguments before Kit processing.
            Method open = A23BrowserKitAdapter.class.getMethod("openCompanion", shellType, String.class, byte[].class,
                A23BrowserKitAdapter.HandoffInvocation.class);
            var observed = new AtomicBoolean();
            A23BrowserKitAdapter.HandoffInvocation invokeKit = (method, receiver, arguments) -> {
                require(method.equals(kit) && receiver == shell, "Expected the installed B41 method on the Personal shell");
                require(arguments.length == 2 && shown.text().equals(arguments[0])
                    && Arrays.equals(jpeg, (byte[]) arguments[1]), "Kit received different text or JPEG bytes");
                observed.set(true);
                return invoke(method, receiver, arguments);
            };
            test.ui(() -> {
                var preview = new AskSharePreview((text, image, current, delivered) -> {
                    require(current.getAsBoolean(), "Owner continuation expired before invocation");
                    delivered.accept(Boolean.TRUE.equals(invoke(open, A23BrowserKitAdapter.INSTANCE,
                        shell, text, image, invokeKit)));
                });
                preview.show(shown);
                var acknowledged = new AtomicBoolean();
                require(preview.ownerContinues(acknowledged::set) && observed.get(), "Preview never invoked B41");
                require(acknowledged.get() && preview.attachment() == null, "Kit refused the observed invocation");
                return null;
            });
        } finally {
            Activity preview = share;
            Activity full = browser;
            test.ui(() -> {
                if (preview != null && !preview.isDestroyed()) preview.finish();
                if (full != null && !full.isDestroyed()) full.finish();
                return null;
            });
            source.delete();
        }
    }

    private static View awaitEligibleTab(MiniPlaybackInstrumentation test, BrowserActivity full, Class<?> shellType,
            String page, String pageTitle) throws NoSuchMethodException {
        Method selectedTab = shellType.getMethod("selectedPersonalTab");
        Method address = selectedTab.getReturnType().getMethod("getAddress");
        return test.await("B41 needs the selected HTTPS fixture to finish loading", () -> {
            // B29 mirrors the ordinary page title onto its Activity when the visible page updates.
            if (!full.hasWindowFocus() || !pageTitle.contentEquals(full.getTitle())) return null;
            View shell = find(full.getWindow().getDecorView(), View.class, shellType::isInstance);
            Object tab = shell == null ? null : invoke(selectedTab, shell);
            return tab != null && page.equals(invoke(address, tab)) ? shell : null;
        });
    }

    private static Method handoffMethod(Class<?> shellType) {
        try { return shellType.getMethod("openCompanionHandoff", String.class, byte[].class); }
        catch (NoSuchMethodException beforeB41) { return null; }
    }

    private static void writePhoto(File file) throws Exception {
        Bitmap pixels = Bitmap.createBitmap(24, 15, Bitmap.Config.ARGB_8888);
        try (var output = new FileOutputStream(file)) {
            pixels.eraseColor(0xff187c52);
            pixels.setPixel(4, 7, 0xffd33426);
            require(pixels.compress(Bitmap.CompressFormat.PNG, 100, output), "Could not create test photo");
        } finally {
            pixels.recycle();
        }
    }

    private static Object invoke(Method method, Object receiver, Object... arguments) {
        try { return method.invoke(receiver, arguments); }
        catch (ReflectiveOperationException failure) { throw new AssertionError("Invocation failed", failure); }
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
