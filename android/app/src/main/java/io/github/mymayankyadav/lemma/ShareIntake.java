package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Process;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import io.github.mymayankyadav.lemma.bridge.ShareFilePolicy;
import io.github.mymayankyadav.lemma.bridge.ShareInbox;
import io.github.mymayankyadav.lemma.bridge.ShareIntakeAdapter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One queue for share-sheet intents and user-initiated Storage Access Framework results. */
public final class ShareIntake {
    private ShareIntake() {}

    static final long MAX_BYTES = ShareFilePolicy.MAX_BYTES;
    private static final ShareInbox inbox = new ShareInbox();

    /** Whether a file is something Lemma can add as a source. Pure. */
    public static boolean acceptedFile(String name, String mime) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        String m = mime == null ? "" : mime.toLowerCase(java.util.Locale.ROOT);
        return m.equals("application/pdf") || m.equals("application/x-tex") || m.equals("text/x-tex") || m.equals("text/markdown")
            || m.equals("text/x-markdown") || n.endsWith(".pdf") || n.endsWith(".tex") || n.endsWith(".latex") || n.endsWith(".ltx")
            || n.endsWith(".md") || n.endsWith(".markdown");
    }

    /** Money receipts are a separate destination from study sources. No SVG or executable image formats. */
    public static boolean acceptedMoneyFile(String name, String mime) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        String m = mime == null ? "" : mime.toLowerCase(java.util.Locale.ROOT);
        return m.equals("image/jpeg") || m.equals("image/png") || m.equals("image/webp") || m.equals("text/tab-separated-values")
            || m.equals("text/csv") || m.equals("text/comma-separated-values") || m.equals("application/csv")
            || m.equals("application/vnd.ms-excel") || m.equals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp") || n.endsWith(".tsv")
            || n.endsWith(".csv") || n.endsWith(".xls") || n.endsWith(".xlsx");
    }

    /** A safe file name: no path separators or control characters, at most 120 characters. Pure. */
    public static String safeName(String name) {
        String base = name == null || name.trim().isEmpty() ? "shared" : name.trim();
        base = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        return base.length() > 120 ? base.substring(base.length() - 120) : base;
    }

    static String owner(Context context) {
        SessionStore.Session current = SessionStore.load(context);
        if (current == null || current.ownerId.isEmpty()) return "";
        String session = current.authSessionId();
        return session.isEmpty() ? "" : new JSONArray().put(current.ownerId).put(session).toString();
    }

    static boolean unlocked(Activity activity) {
        KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
        return activity instanceof MainActivity host && host.acceptsShares() && keyguard != null
            && !keyguard.isDeviceLocked() && !keyguard.isKeyguardLocked();
    }

    static void clear() { inbox.clear(); }
    static void lock() { inbox.lock(); }
    static boolean hasFiles() { return inbox.hasFiles(); }
    static boolean pending() { return inbox.hasFiles() || inbox.waiting(); }

    /** The web layer clears the session before every sign-in, so a waiting share cannot end here. */
    static void signedOut() { inbox.lock(); }

    static void signedIn(Context context) {
        SessionStore.Session current = SessionStore.load(context);
        String account = current == null ? "" : current.ownerId;
        inbox.signIn(owner(context), owner -> {
            try { return new JSONArray(owner).getString(0).equals(account); }
            catch (JSONException unknown) { return false; }
        });
    }

    /**
     * Saved state carries just a boolean. After a process restart a file intake client is asked to pick the files again,
     * and a client without it gets the share from the original intent, as it always did.
     */
    static void recover(Context context, Intent intent) {
        if (pending()) return;
        if (isShare(intent)) enqueue(context, intent, false, true, owner(context));
        else inbox.offer(owner(context), "share", Collections.singletonList(""), "", 0, "", "", SystemClock.elapsedRealtime());
    }

    private static boolean isShare(Intent intent) {
        return intent != null && (Intent.ACTION_SEND.equals(intent.getAction())
            || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()));
    }

    public static boolean capture(Context context, Intent intent) {
        if (!isShare(intent)) return false;
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return true;
        if (enqueue(context, intent, false, false, owner(context))) LemmaNativePlugin.signal("shareReceived");
        return true;
    }

    static void picked(Context context, Intent intent, String owner) {
        if (intent != null && !owner.isEmpty() && owner.equals(owner(context))) enqueue(context, intent, true, false, owner);
    }

    private static boolean enqueue(Context context, Intent intent, boolean picker, boolean restarted, String owner) {
        // Null stands for an entry that is not a file address.
        var addresses = new ArrayList<String>();
        List<String> locations = Collections.singletonList("denied"), streams = null;
        String text = "", subject = "", type = "";
        try {
            type = intent.getType();
            if (picker && intent.getData() != null) addresses.add(intent.getData().toString());
            if (!picker) {
                boolean multiple = Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()), typed = false;
                if (intent.hasExtra(Intent.EXTRA_STREAM)) {
                    Object value = intent.getExtras().get(Intent.EXTRA_STREAM);
                    if (multiple && value instanceof ArrayList<?> values) {
                        for (Object element : values) addresses.add(address(element));
                        typed = true;
                    } else {
                        addresses.add(address(value));
                        typed = !multiple && value instanceof Uri;
                    }
                }
                CharSequence body = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                String title = intent.getStringExtra(Intent.EXTRA_SUBJECT);
                text = body == null ? "" : body.toString();
                subject = title == null ? "" : title;
                streams = typed ? new ArrayList<>(addresses) : new ArrayList<>();
            }
            // Beside plain text, ClipData holds only the picture of a link preview.
            ClipData clip = addresses.isEmpty() && !text.isEmpty() ? null : intent.getClipData();
            for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                if (item.getIntent() != null) addresses.add(null);
                else if (item.getUri() != null) addresses.add(item.getUri().toString());
            }
            locations = ShareFilePolicy.selection(addresses, address -> permitted(context, Uri.parse(address)));
            if (locations.isEmpty() ? picker || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()) : restarted) {
                locations = Collections.singletonList("");
            }
        } catch (RuntimeException malformed) { /* Offered as one file that could not be read. */ }
        return inbox.offer(owner, picker ? "picker" : "share", locations, streams, type, 0, text, subject,
            SystemClock.elapsedRealtime());
    }

    private static String address(Object value) { return value instanceof Uri uri ? uri.toString() : null; }

    /** A provider's file, and never one that Lemma itself offers to other apps. */
    private static boolean source(Context context, String address) {
        return ShareFilePolicy.contentSource(address, context.getPackageName() + ".fileprovider");
    }

    /**
     * The same rule for an address as another app may write it: with a profile, escapes or a fragment. The authority is
     * read as Android's resolver reads it. A file path can only name Lemma's own storage.
     */
    private static boolean ownFile(Context context, Uri uri) {
        String authority = uri.getAuthority();
        return "file".equals(uri.getScheme()) || authority != null
            && authority.substring(authority.lastIndexOf('@') + 1).equalsIgnoreCase(context.getPackageName() + ".fileprovider");
    }

    private static boolean permitted(Context context, Uri uri) {
        return source(context, uri.toString())
            && context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Reads providers, so it can be slow. The answer counts only once deliver has checked it. */
    static ShareInbox.Answer take(Context context, String owner, boolean picker) throws JSONException {
        long generation = inbox.generation();
        JSONArray out = picker ? new JSONArray() : inbox.outstanding(owner);
        List<ShareInbox.Batch> batches = inbox.take(owner, picker);
        boolean complete = false;
        try {
            for (ShareInbox.Batch batch : batches) {
                if (batch.locations().isEmpty()) {
                    out.put(text(batch));
                    continue;
                }
                JSONArray files = new JSONArray();
                for (String location : batch.locations()) {
                    JSONObject item = describe(context, batch, location);
                    if (item != null) files.put(item);
                }
                out.put(ShareIntakeAdapter.batch(batch.id(), files, batch.droppedCount()));
            }
            complete = true;
            return new ShareInbox.Answer(generation, batches, out);
        } finally {
            if (!complete) inbox.restore(batches);
        }
    }

    static JSONArray deliver(ShareInbox.Answer answer, boolean allowed) { return inbox.deliver(answer, allowed); }

    private static JSONObject text(ShareInbox.Batch batch) throws JSONException {
        return new JSONObject().put("kind", "text").put("text", batch.text()).put("subject", batch.subject());
    }

    private static JSONObject describe(Context context, ShareInbox.Batch batch, String location) throws JSONException {
        String name = "shared", mime = "";
        long size = -1;
        try {
            Uri uri = Uri.parse(location);
            if (!permitted(context, uri)) throw new IOException("Unavailable");
            ContentResolver resolver = context.getContentResolver();
            String hint = resolver.getType(uri);
            try (Cursor c = metadata(resolver, uri)) {
                if (c != null && c.moveToFirst()) {
                    int display = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int bytes = c.getColumnIndex(OpenableColumns.SIZE);
                    if (display >= 0 && !c.isNull(display)) name = safeName(c.getString(display));
                    if (bytes >= 0 && !c.isNull(bytes)) size = c.getLong(bytes);
                }
            }
            mime = ShareFilePolicy.type(name, hint == null ? batch.hint() : hint);
            if (size > MAX_BYTES) return inbox.issue(batch, "", name, mime, size, "denied");
            if (mime.isEmpty()) return inbox.issue(batch, "", name, "application/octet-stream", size, "denied");
            if (size < 0) {
                try (var descriptor = resolver.openAssetFileDescriptor(uri, "r")) {
                    if (descriptor != null) size = descriptor.getLength();
                }
                if (size > MAX_BYTES) return inbox.issue(batch, "", name, mime, size, "denied");
            }
            if (size <= 0 || !batch.owner().equals(owner(context))) throw new IOException("Unavailable");
            return inbox.issue(batch, location, name, mime, size, "ready");
        } catch (IOException | RuntimeException denied) {
            return inbox.issue(batch, "", name, mime, size, location.isEmpty() ? "expired" : "denied");
        }
    }

    private static Cursor metadata(ContentResolver resolver, Uri uri) {
        return resolver.query(uri, new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
    }

    static InputStream read(Context context, String ref) throws IOException {
        return inbox.consume(owner(context), ref, location -> {
            Uri uri = Uri.parse(location);
            if (!permitted(context, uri)) throw new IOException("Grant expired");
            return context.getContentResolver().openInputStream(uri);
        });
    }

    static void discard(String owner, String id, List<String> refs) { inbox.revoke(owner, id, refs); }

    /**
     * A web client without file intake gets what it always got: text, or at most five files copied into the cache.
     * The names and types stay as Android sent them, and a share with an unreadable file is dropped.
     * The answer counts only once deliverCopies has checked it.
     */
    static ShareInbox.Answer takeCopies(Context context, String owner) throws JSONException {
        File dir = new File(context.getCacheDir(), "shared");
        ContentResolver resolver = context.getContentResolver();
        JSONArray out = new JSONArray();
        List<ShareInbox.Batch> batches = inbox.takeStreams(owner);
        boolean complete = false;
        try {
            for (ShareInbox.Batch batch : batches) {
                List<String> streams = batch.streams();
                if (streams.isEmpty()) {
                    out.put(text(batch));
                    continue;
                }
                JSONArray files = new JSONArray();
                try {
                    for (String stream : streams.subList(0, Math.min(ShareFilePolicy.LIMIT, streams.size()))) {
                        Uri uri = stream == null ? null : Uri.parse(stream);
                        if (uri == null || ownFile(context, uri)) throw new IOException("Unavailable");
                        String name = "shared", mime = resolver.getType(uri);
                        long size = -1;
                        try (Cursor c = metadata(resolver, uri)) {
                            if (c != null && c.moveToFirst()) {
                                if (!c.isNull(0)) name = c.getString(0);
                                if (!c.isNull(1)) size = c.getLong(1);
                            }
                        }
                        JSONObject file = copy(dir, name, mime == null ? batch.hint() : mime, size,
                            () -> resolver.openInputStream(uri));
                        if (file != null) files.put(file);
                    }
                } catch (IOException | RuntimeException unreadable) {
                    delete(files);
                    continue;
                }
                out.put(new JSONObject().put("kind", "file").put("files", files));
            }
            complete = true;
            return new ShareInbox.Answer(0, batches, out);
        } finally {
            if (!complete) inbox.restore(batches);
        }
    }

    static JSONArray deliverCopies(ShareInbox.Answer answer, boolean allowed) {
        for (int i = 0; !allowed && i < answer.items().length(); i++) {
            delete(answer.items().optJSONObject(i).optJSONArray("files"));
        }
        return inbox.deliverStreams(answer, allowed);
    }

    private static void delete(JSONArray files) {
        for (int i = 0; files != null && i < files.length(); i++) {
            new File(files.optJSONObject(i).optString("path")).delete();
        }
    }

    @FunctionalInterface interface Source { InputStream open() throws IOException; }

    /** One cache copy, or null for a file that Lemma does not accept. The declared type decides, not the content. */
    static JSONObject copy(File dir, String name, String mime, long size, Source source) throws IOException, JSONException {
        if (!acceptedFile(name, mime) && !acceptedMoneyFile(name, mime) || size > MAX_BYTES) return null;
        dir.mkdirs();
        File target = new File(dir, UUID.randomUUID() + "-" + safeName(name));
        long written = 0;
        try (InputStream in = source.open()) {
            if (in == null) return null;
            try (OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while (written <= MAX_BYTES && (read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    written += read;
                }
            }
        } catch (IOException | RuntimeException failure) {
            target.delete();
            throw failure;
        }
        if (written == 0 || written > MAX_BYTES) {
            target.delete();
            return null;
        }
        return new JSONObject().put("path", target.getAbsolutePath()).put("name", safeName(name))
            .put("mime", mime == null ? "" : mime).put("size", written);
    }

    public static void ack(Context context, JSONArray paths) {
        File dir = new File(context.getCacheDir(), "shared");
        for (int i = 0; i < paths.length(); i++) {
            try {
                File file = new File(paths.optString(i)).getCanonicalFile();
                if (dir.getCanonicalFile().equals(file.getParentFile())) file.delete();
            } catch (IOException ignored) {}
        }
    }
}
