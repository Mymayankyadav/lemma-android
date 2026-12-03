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
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/** One foreground operation on an explicitly selected local Pad document. */
final class PadDocuments {
    private static final String STORAGE = "com.android.externalstorage.documents";
    private static final Set<String> PICKERS = Set.of("com.android.documentsui", "com.google.android.documentsui");
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern ROUTE = Pattern.compile("/pad\\?path=[A-Za-z0-9_-]{1,180}"
        + "&checkpoint=(?:[A-Za-z0-9._+~-]|%[0-9A-Fa-f]{2}){1,180}");
    private final AppearanceActivity activity;
    private final WebView view;
    private final ActivityResultLauncher<Intent> picker;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private boolean listening;
    private boolean resumed;
    private String document;
    private String address;
    private String generation;
    private Pending pending;

    enum Receipt { SAVED, READ, FAILED, CANCELLED }

    /** The first byte and cancellation compete for one decision. Retirement also ends delivery. */
    static final class WriteLease {
        private enum State { OPEN, WRITING, SAVED, READ, FAILED, CANCELLED }
        private final AtomicReference<State> state = new AtomicReference<>(State.OPEN);
        private final CancellationSignal opening = new CancellationSignal();
        private boolean retired;

        boolean beginWrite() { return state.compareAndSet(State.OPEN, State.WRITING); }

        void cancelBeforeWrite() {
            if (state.compareAndSet(State.OPEN, State.CANCELLED)) opening.cancel();
        }

        void retire() {
            retired = true;
            cancelBeforeWrite();
        }

        boolean retired() { return retired; }

        Receipt finish(boolean saved) {
            state.compareAndSet(State.OPEN, State.FAILED);
            state.compareAndSet(State.WRITING, saved ? State.SAVED : State.FAILED);
            return receipt();
        }

        Receipt finishRead(boolean read) {
            state.compareAndSet(State.OPEN, read ? State.READ : State.FAILED);
            return receipt();
        }

        private Receipt receipt() {
            return switch (state.get()) {
                case SAVED -> Receipt.SAVED;
                case READ -> Receipt.READ;
                case CANCELLED -> Receipt.CANCELLED;
                default -> Receipt.FAILED;
            };
        }

        Receipt delivery(Receipt receipt) { return retired ? null : receipt; }
    }

    private static final class Pending {
        final String address;
        final String id;
        final JavaScriptReplyProxy reply;
        final long openedAt = System.currentTimeMillis();
        final WriteLease lease = new WriteLease();
        final boolean restore;
        PadSavePayload payload;
        Intent selection;
        boolean returned;
        boolean workerStarted;
        Receipt receipt;
        String backup;
        int result;

        Pending(String address, String id, JavaScriptReplyProxy reply, boolean restore, PadSavePayload payload) {
            this.address = address;
            this.id = id;
            this.reply = reply;
            this.restore = restore;
            this.payload = payload;
        }
    }

    PadDocuments(AppearanceActivity activity, WebView view) {
        this.activity = activity;
        this.view = view;
        // A restored/recreated Activity must never adopt an old chooser result.
        picker = activity.getActivityResultRegistry().register("lemma-pad-document-" + UUID.randomUUID(),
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
        retire();
    }

    void committed(String url) {
        document = AppearanceRequest.document(url);
        navigation(url);
    }

    void navigation(String url) {
        if (document == null || Objects.equals(address, url)) return;
        address = url;
        retire();
        publish();
    }

    void resume() {
        resumed = true;
        publish();
        advance();
    }

    void pause() {
        resumed = false;
        generation = null;
        if (listening && document != null) sendGeneration("null");
        cancelUncommittedWork();
    }

    void focusChanged(boolean focused) {
        if (focused) advance();
        else cancelUncommittedWork();
    }

    private void cancelUncommittedWork() {
        if (pending != null && pending.workerStarted) pending.lease.cancelBeforeWrite();
    }

    void destroy() {
        pageStarted();
        pending = null;
        picker.unregister();
        io.shutdown();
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
        if (sender != view || !ownsFrame(origin, mainFrame)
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
        char kind = data.charAt(68);
        boolean restore = kind == 'r';
        PadSavePayload payload = restore ? null : PadSavePayload.read(kind, data.substring(70));
        if (restore ? data.length() != 70 : payload == null) {
            send(reply, id, "refused");
            return;
        }

        Intent intent = new Intent(restore ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(restore ? PadBackupRead.MIME : payload.mime())
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(STORAGE, "primary:Download"));
        if (!restore) intent.putExtra(Intent.EXTRA_TITLE, payload.title());
        PackageManager packages = activity.getPackageManager();
        for (String picker : PICKERS) {
            intent.setPackage(picker);
            var receiver = packages.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY);
            if (receiver == null || !picker.equals(receiver.activityInfo.packageName)) continue;
            intent.setClassName(picker, receiver.activityInfo.name);
            pending = new Pending(address, id, reply, restore, payload);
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

    static boolean ownsFrame(Uri origin, boolean mainFrame) {
        return mainFrame && origin != null && AppearanceActivity.ORIGIN.equals(origin.toString());
    }

    private void acceptResult(int result, Intent selection) {
        if (pending != null && !pending.returned) {
            pending.returned = true;
            pending.result = result;
            if (!pending.lease.retired()) pending.selection = selection;
            advance();
        }
    }

    private void advance() {
        Pending operation = pending;
        if (operation == null || !operation.returned) return;
        if (operation.lease.retired()) {
            if (!operation.workerStarted || operation.receipt != null) pending = null;
            return;
        }
        if (!resumed || !activity.hasWindowFocus()) return;
        if (!owns(operation.address)) {
            retire();
            return;
        }
        if (operation.receipt != null) {
            pending = null;
            var receipt = operation.lease.delivery(operation.receipt);
            String result = receipt == Receipt.READ ? "read|" + operation.backup : receipt.name().toLowerCase(Locale.ROOT);
            operation.backup = null;
            send(operation.reply, operation.id, result);
            if (generation == null) publish();
            return;
        }
        if (operation.workerStarted) return;
        if (operation.result != Activity.RESULT_OK) {
            operation.lease.cancelBeforeWrite();
            receiveReceipt(operation, operation.lease.finish(false), null);
            return;
        }
        Uri uri = selectedLocalDocument(operation.selection, operation.restore);
        if (uri == null) {
            receiveReceipt(operation, operation.lease.finish(false), null);
            return;
        }
        PadSavePayload payload = operation.payload;
        operation.payload = null;
        operation.selection = null;
        operation.workerStarted = true;
        io.execute(() -> {
            var resolver = activity.getContentResolver();
            if (operation.restore) {
                String backup = PadBackupRead.read(resolver, uri, operation.lease.opening);
                Receipt receipt = operation.lease.finishRead(backup != null);
                activity.runOnUiThread(() -> receiveReceipt(operation, receipt, backup));
            } else {
                boolean saved = freshEmptyDocument(resolver, uri, operation.openedAt, operation.lease.opening)
                    && write(resolver, uri, payload.bytes(), operation.lease);
                Receipt receipt = operation.lease.finish(saved);
                activity.runOnUiThread(() -> receiveReceipt(operation, receipt, null));
            }
        });
    }

    private Uri selectedLocalDocument(Intent selection, boolean restore) {
        if (selection == null || selection.getClipData() != null) return null;
        Uri uri = selection.getData();
        int access = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (!restore) access |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        if (!localDocument(uri) || (selection.getFlags() & access) != access
                || (selection.getFlags() & Intent.FLAG_GRANT_PREFIX_URI_PERMISSION) != 0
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

    static boolean write(ContentResolver resolver, Uri uri, byte[] bytes, WriteLease lease) {
        try {
            ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, "rw", lease.opening);
            if (descriptor == null) return false;
            try (var output = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
                var stat = Os.fstat(descriptor.getFileDescriptor());
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != 0) return false;
                if (!lease.beginWrite()) return false;
                output.write(bytes);
                output.flush();
            }
            return true;
        } catch (IOException | ErrnoException | IllegalArgumentException | SecurityException | OperationCanceledException failed) {
            return false;
        }
    }

    private void retire() {
        if (pending == null) return;
        pending.payload = null;
        pending.selection = null;
        pending.backup = null;
        pending.lease.retire();
        advance();
    }

    private void receiveReceipt(Pending operation, Receipt receipt, String backup) {
        if (pending != operation) return;
        operation.receipt = receipt;
        if (receipt == Receipt.READ && !operation.lease.retired()) operation.backup = backup;
        advance();
    }

    private static void send(JavaScriptReplyProxy reply, String id, String result) {
        try {
            reply.postMessage(id + "|" + result);
        } catch (IllegalStateException detached) {
            // The JavaScript receiver belonged to the old document.
        }
    }
}
