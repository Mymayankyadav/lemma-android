package io.github.mymayankyadav.lemma.canary;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.webkit.WebView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.io.IOException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** One foreground export to a single newly created on-device document. */
final class PadDocumentSave {
    private static final String STORAGE = "com.android.externalstorage.documents";
    private static final Set<String> PICKERS = Set.of("com.android.documentsui", "com.google.android.documentsui");
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern ROUTE = Pattern.compile("/pad\\?path=[A-Za-z0-9_-]{1,180}"
        + "&checkpoint=(?:[A-Za-z0-9._+~-]|%[0-9A-Fa-f]{2}){1,180}");
    private final AppearanceActivity activity;
    private final WebView view;
    private final ActivityResultLauncher<Intent> picker;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private boolean listening;
    private boolean resumed;
    private String document;
    private String address;
    private String generation;
    private Pending pending;

    private static final class Pending {
        final String address;
        final String id;
        final JavaScriptReplyProxy reply;
        final long openedAt = System.currentTimeMillis();
        final CancellationSignal cancel = new CancellationSignal();
        PadSavePayload payload;
        Intent selection;
        boolean returned;
        boolean writing;
        int result;

        Pending(String address, String id, JavaScriptReplyProxy reply, PadSavePayload payload) {
            this.address = address;
            this.id = id;
            this.reply = reply;
            this.payload = payload;
        }
    }

    PadDocumentSave(AppearanceActivity activity, WebView view) {
        this.activity = activity;
        this.view = view;
        // A restored/recreated Activity must never adopt an old chooser result.
        picker = activity.getActivityResultRegistry().register("lemma-pad-save-" + UUID.randomUUID(),
            new ActivityResultContracts.StartActivityForResult(),
            result -> acceptResult(result.getResultCode(), result.getData()));
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return;
        try {
            WebViewCompat.addWebMessageListener(view, "lemmaPadSave", Set.of(AppearanceActivity.ORIGIN), this::receive);
            listening = true;
        } catch (IllegalArgumentException | UnsupportedOperationException unavailable) {
            // The offline host has no generic save or share fallback.
        }
    }

    void pageStarted() {
        document = null;
        address = null;
        generation = null;
        invalidate(false);
    }

    void committed(String url) {
        document = AppearanceRequest.document(url);
        navigation(url);
    }

    void navigation(String url) {
        if (document == null || Objects.equals(address, url)) return;
        address = url;
        invalidate(true);
        publish();
    }

    void resume() {
        resumed = true;
        publish();
        completeSelection();
    }

    void pause() {
        resumed = false;
        generation = null;
        if (listening && document != null) sendGeneration("null");
        if (pending != null && pending.writing) invalidate(true);
    }

    void focus() {
        completeSelection();
    }

    void destroy() {
        pageStarted();
        pending = null;
        picker.unregister();
        writer.shutdownNow();
    }

    private boolean owns(String url) {
        if (document == null || url == null || !url.equals(address) || !url.equals(view.getUrl())
                || !document.equals(AppearanceRequest.document(url))) return false;
        String route = Uri.parse(url).getEncodedFragment();
        return route != null && ROUTE.matcher(route).matches();
    }

    private void publish() {
        if (!listening || document == null) return;
        generation = resumed && owns(address) ? UUID.randomUUID().toString().replace("-", "") : null;
        sendGeneration(generation == null ? "null" : "'" + generation + "'");
    }

    private void sendGeneration(String value) {
        view.evaluateJavascript("window.lemmaPadSaveGeneration=" + value, null);
    }

    private void receive(WebView sender, WebMessageCompat message, Uri origin, boolean mainFrame,
                         JavaScriptReplyProxy reply) {
        if (sender != view || !mainFrame || origin == null || !AppearanceActivity.ORIGIN.equals(origin.toString())
                || message.getType() != WebMessageCompat.TYPE_STRING) return;
        String data = message.getData();
        // A fixed, bounded header leaves every following byte exclusively for the closed Pad payload.
        if (data == null || data.length() < 70 || !data.startsWith("1|") || data.charAt(34) != '|'
                || data.charAt(67) != '|' || data.charAt(69) != '|') return;
        String id = data.substring(35, 67);
        if (!TOKEN.matcher(id).matches()) return;
        if (data.length() > PadSavePayload.MAX_BYTES + 70 || !resumed || !activity.hasWindowFocus()
                || !owns(address) || generation == null || !data.regionMatches(2, generation, 0, 32)
                || pending != null) {
            send(reply, id, "refused");
            return;
        }
        PadSavePayload payload = PadSavePayload.read(data.charAt(68), data.substring(70));
        if (payload == null) {
            send(reply, id, "refused");
            return;
        }

        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(payload.mime())
            .putExtra(Intent.EXTRA_TITLE, payload.title())
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(STORAGE, "primary:Download"));
        PackageManager packages = activity.getPackageManager();
        for (String picker : PICKERS) {
            intent.setPackage(picker);
            var receiver = packages.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY);
            if (receiver == null || !picker.equals(receiver.activityInfo.packageName)) continue;
            intent.setClassName(picker, receiver.activityInfo.name);
            pending = new Pending(address, id, reply, payload);
            generation = null; // This admission token is single-use, including if the launch fails.
            try {
                this.picker.launch(intent);
                return;
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                pending = null;
                break;
            }
        }
        publish();
        send(reply, id, "failed");
    }

    private void acceptResult(int result, Intent selection) {
        if (pending != null && !pending.returned) {
            pending.returned = true;
            pending.result = result;
            pending.selection = selection;
            completeSelection();
        }
    }

    private void completeSelection() {
        Pending operation = pending;
        if (operation == null || !operation.returned || operation.writing || !resumed
                || !activity.hasWindowFocus()) return;
        if (operation.payload == null || !owns(operation.address)) {
            pending = null;
            return;
        }
        if (operation.result != Activity.RESULT_OK) {
            finish(operation, "cancelled");
            return;
        }
        Uri uri = localDestination(operation.selection);
        if (uri == null) {
            finish(operation, "failed");
            return;
        }
        byte[] bytes = operation.payload.bytes();
        operation.payload = null;
        operation.selection = null;
        operation.writing = true;
        writer.execute(() -> {
            var resolver = activity.getContentResolver();
            boolean saved = freshEmptyDocument(resolver, uri, operation.openedAt, operation.cancel)
                && write(resolver, uri, bytes, operation.cancel);
            activity.runOnUiThread(() -> finish(operation, saved ? "saved" : "failed"));
        });
    }

    private Uri localDestination(Intent selection) {
        if (selection == null || selection.getClipData() != null) return null;
        Uri uri = selection.getData();
        int access = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        if (!localDocument(uri) || (selection.getFlags() & access) != access
                || activity.checkUriPermission(uri, Process.myPid(), Process.myUid(), access) != PackageManager.PERMISSION_GRANTED
                || activity.getPackageManager().resolveContentProvider(STORAGE, PackageManager.MATCH_SYSTEM_ONLY) == null
                || !DocumentsContract.isDocumentUri(activity, uri)) return null;
        return uri;
    }

    static boolean localDocument(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme()) || !STORAGE.equals(uri.getAuthority())
                || uri.getQuery() != null || uri.getFragment() != null) return false;
        var parts = uri.getPathSegments();
        if (parts.size() != 2 || !"document".equals(parts.get(0)) || !parts.get(1).startsWith("primary:")) return false;
        for (String part : parts.get(1).substring("primary:".length()).split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part) || part.indexOf('\\') >= 0
                    || part.indexOf(0) >= 0) return false;
        }
        return true;
    }

    private static boolean freshEmptyDocument(ContentResolver resolver, Uri uri, long openedAt, CancellationSignal cancel) {
        // Some DocumentsUI builds also offer explicit replacement. Only a newly created empty file is eligible.
        var columns = new String[]{DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED};
        try (var cursor = resolver.query(uri, columns, null, null, null, cancel)) {
            return cursor != null && cursor.moveToFirst() && !cursor.isNull(0) && cursor.getLong(0) == 0
                && !cursor.isNull(1) && cursor.getLong(1) >= openedAt && !cursor.moveToNext();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static boolean write(ContentResolver resolver, Uri uri, byte[] bytes, CancellationSignal cancel) {
        try {
            ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, "rw", cancel);
            if (descriptor == null) return false;
            try (var output = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
                var stat = Os.fstat(descriptor.getFileDescriptor());
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != 0) return false;
                cancel.throwIfCanceled();
                output.write(bytes);
                output.flush();
            }
            return !cancel.isCanceled();
        } catch (IOException | ErrnoException | IllegalArgumentException | SecurityException | OperationCanceledException failed) {
            return false;
        }
    }

    private void invalidate(boolean reply) {
        if (pending == null) return;
        pending.payload = null;
        pending.selection = null;
        pending.cancel.cancel();
        if (reply) send(pending.reply, pending.id, "cancelled");
        if (pending.returned && !pending.writing) pending = null;
    }

    private void finish(Pending operation, String result) {
        if (pending != operation) return;
        pending = null;
        if (resumed && !operation.cancel.isCanceled() && owns(operation.address)) send(operation.reply, operation.id, result);
        if (generation == null) publish();
    }

    private static void send(JavaScriptReplyProxy reply, String id, String result) {
        try {
            reply.postMessage(id + "|" + result);
        } catch (IllegalStateException detached) {
            // The JavaScript receiver belonged to the old document.
        }
    }
}
