package io.github.mymayankyadav.lemma.browser;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Shared browser entry points for the app and the browser activity. */
public final class BrowserEntry {
    private static final String FROM_WORKSPACE = "io.github.mymayankyadav.lemma.browser.FROM_WORKSPACE";
    private static final String ACCESS_REQUEST = "io.github.mymayankyadav.lemma.life.ACCESS_REQUEST";

    /** How the open browser window takes a start, or null while there is none. */
    private static volatile Consumer<Intent> window;
    private static volatile Consumer<Intent> workspace;
    private static volatile BiPredicate<Context, Runnable> transition;

    // Installed only by a host that can display an in-app field transition.
    static void pageTransition(BiPredicate<Context, Runnable> open) {
        transition = open;
    }

    /** A first start can also come from the other window in the same task. */
    public static void workspaceOpened(Consumer<Intent> bringForward) {
        workspace = bringForward;
    }

    public static void workspaceClosed(Consumer<Intent> bringForward) {
        if (workspace == bringForward) workspace = null;
    }

    public static boolean fromBrowser(Intent request) {
        Consumer<Intent> open = window;
        if (open == null) return false;
        open.accept(request);
        return true;
    }

    private BrowserEntry() {}

    public static boolean isAvailable(Context context) {
        return context.getResources().getBoolean(R.bool.lemma_browser_enabled);
    }

    public static boolean isWebAddress(String url) {
        return canonicalWebAddress(url) != null;
    }

    /** The same IDNA and path encoding used by the ordinary browser's public entry point. */
    public static String canonicalWebAddress(String url) {
        return BrowserIntent.webAddress(url);
    }

    /** Request the native Companion draft. The caller has already prepared and previewed the attachment. */
    public static void openAskHandoff(Context context, String text, byte[] sanitizedJpeg,
            BooleanSupplier current, Consumer<Boolean> delivered) {
        BrowserSearch.openAskHandoff(context, text, sanitizedJpeg, current, delivered);
    }

    /** Open a request for review. The Activity resolves it against the signed-in owner's requests. */
    public static Intent accessIntent(Context context, UUID request) {
        Intent intent = new Intent(context, BrowserActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(ACCESS_REQUEST, request.toString());
        if (Build.VERSION.SDK_INT >= 29) intent.setIdentifier(request.toString());
        return intent;
    }

    static UUID accessRequest(Intent intent) {
        if (intent == null || !Intent.ACTION_MAIN.equals(intent.getAction()) || intent.getData() != null) return null;
        try {
            String value = intent.getStringExtra(ACCESS_REQUEST);
            if (value == null || value.length() != 36) return null;
            UUID id = UUID.fromString(value);
            return id.toString().equals(value) ? id : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    public static boolean open(Context context, String url) {
        return open(context, url, false);
    }

    static boolean reopen(Context context) { return open(context, null, true); }

    static boolean fromWorkspace(Intent request) {
        try {
            return request != null && "1".equals(request.getStringExtra(FROM_WORKSPACE));
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static boolean open(Context context, String url, boolean returning) {
        if (!isAvailable(context)) return false;

        Intent intent = new Intent(context, BrowserActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (returning) intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        String keep = null;
        if (url == null) {
            intent.setAction(Intent.ACTION_MAIN);
        } else {
            String address = BrowserIntent.webAddress(url);
            if (address == null) return false;
            if (BrowserLinks.opensPrivate(BrowserLinks.newTabsPrivate(context), Build.VERSION.SDK_INT, false)) {
                // As a VIEW it would look like a link from another app, and open Private.
                keep = address;
                intent.setAction(Intent.ACTION_MAIN);
            } else {
                intent.setAction(Intent.ACTION_VIEW);
                intent.setData(Uri.parse(address));
            }
        }

        // An own link uses its existing one-use handoff for both the address and its origin.
        if (keep == null && !(context instanceof BrowserEntrance)) intent.putExtra(FROM_WORKSPACE, "1");
        String own = keep;
        Runnable launch = () -> {
            // A field can turn round before launch. Store its one-use address only when actually starting.
            if (own != null) BrowserLinks.keepOwn(own, SystemClock.elapsedRealtime());
            try {
                start(context, intent);
            } catch (ActivityNotFoundException missing) {
                BrowserLinks.takeOwn(SystemClock.elapsedRealtime());
                throw missing;
            }
        };
        try {
            BiPredicate<Context, Runnable> open = transition;
            if (!returning && open != null && open.test(context, () -> {
                intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
                launch.run();
            })) return true;
            launch.run();
            return true;
        } catch (ActivityNotFoundException unavailable) {
            return false;
        }
    }

    /**
     * Every start of the browser window from Lemma goes through here. An open window brings itself forward, also from
     * behind a Private window in the same task. Without one, Android opens it.
     */
    static void start(Context context, Intent intent) {
        // With an identity of its own, a start is never answered by showing the task as the owner left it.
        if (Build.VERSION.SDK_INT >= 29) intent.setIdentifier(UUID.randomUUID().toString());
        if (fromBrowser(intent)) return;
        Consumer<Intent> owner = workspace;
        if (owner != null) owner.accept(intent);
        else context.startActivity(intent);
    }

    static boolean hasWindow() {
        return window != null;
    }

    /** From the browser window, on the main thread. */
    static void windowOpened(Consumer<Intent> bringForward) {
        window = bringForward;
    }

    static void windowClosed(Consumer<Intent> bringForward) {
        if (window == bringForward) window = null;
    }
}
