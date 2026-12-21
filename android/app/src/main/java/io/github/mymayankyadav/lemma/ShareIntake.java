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

    /** Saved state carries just a boolean. A process restart never replays a previous grant. */
    static void recover(Context context) {
        if (!inbox.hasFiles()) inbox.offer(owner(context), "share", Collections.singletonList(""), "",
            0, "", "", SystemClock.elapsedRealtime());
    }

    public static boolean capture(Context context, Intent intent) {
        if (intent == null || !(Intent.ACTION_SEND.equals(intent.getAction())
                || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()))) return false;
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return true;
        if (enqueue(context, intent, false, owner(context))) LemmaNativePlugin.signal("shareReceived");
        return true;
    }

    static void picked(Context context, Intent intent, String owner) {
        if (intent != null && !owner.isEmpty() && owner.equals(owner(context))) enqueue(context, intent, true, owner);
    }

    private static boolean enqueue(Context context, Intent intent, boolean picker, String owner) {
        var locations = new ArrayList<String>();
        String text = "", subject = "", type = "";
        int droppedCount = 0;
        try {
            type = intent.getType();
            if (picker && intent.getData() != null) add(context, locations, intent.getData());
            if (!picker && intent.hasExtra(Intent.EXTRA_STREAM)) {
                Object value = intent.getExtras().get(Intent.EXTRA_STREAM);
                if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()) && value instanceof ArrayList<?> values) {
                    droppedCount = Math.max(0, values.size() - ShareFilePolicy.LIMIT);
                    for (Object element : values) {
                        add(context, locations, element instanceof Uri uri ? uri : null);
                        if (locations.size() > ShareFilePolicy.LIMIT) break;
                    }
                } else add(context, locations, value instanceof Uri uri ? uri : null);
            }
            ClipData clip = intent.getClipData();
            if (clip != null) {
                droppedCount = Math.max(droppedCount, clip.getItemCount() - ShareFilePolicy.LIMIT);
                for (int i = 0; i < clip.getItemCount() && locations.size() <= ShareFilePolicy.LIMIT; i++) {
                    ClipData.Item item = clip.getItemAt(i);
                    if (item.getIntent() != null) add(context, locations, null);
                    else if (item.getUri() != null) add(context, locations, item.getUri());
                }
            }
            if (locations.isEmpty()) {
                if (picker || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) locations.add("");
                else {
                    CharSequence body = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                    String title = intent.getStringExtra(Intent.EXTRA_SUBJECT);
                    text = body == null ? "" : body.toString();
                    subject = title == null ? "" : title;
                }
            }
        } catch (RuntimeException malformed) {
            locations.clear();
            locations.add("denied");
        }
        return inbox.offer(owner, picker ? "picker" : "share", locations, type, droppedCount, text, subject,
            SystemClock.elapsedRealtime());
    }

    private static void add(Context context, List<String> locations, Uri uri) {
        if (uri == null || !permitted(context, uri)) locations.add("denied");
        else if (!locations.contains(uri.toString())) locations.add(uri.toString());
    }

    private static boolean permitted(Context context, Uri uri) {
        return ShareFilePolicy.contentSource(uri.toString(), context.getPackageName() + ".fileprovider")
            && context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    static JSONArray take(Context context, String owner, boolean selection, boolean picker) throws JSONException {
        JSONArray out = selection && !picker ? inbox.outstanding(owner) : new JSONArray();
        for (ShareInbox.Batch batch : inbox.take(owner, picker)) {
            if (batch.locations().isEmpty()) {
                out.put(new JSONObject().put("kind", "text").put("text", batch.text()).put("subject", batch.subject()));
                continue;
            }
            JSONArray files = new JSONArray();
            for (String location : batch.locations()) {
                JSONObject item = describe(context, batch, location, selection);
                if (item != null) files.put(item);
            }
            out.put(selection ? ShareIntakeAdapter.batch(batch.id(), files, batch.droppedCount())
                : new JSONObject().put("kind", "file").put("files", files));
        }
        return out;
    }

    private static JSONObject describe(Context context, ShareInbox.Batch batch, String location, boolean selection)
            throws JSONException {
        String name = "shared", mime = "";
        long size = -1;
        try {
            Uri uri = Uri.parse(location);
            if (!permitted(context, uri)) throw new IOException("Unavailable");
            ContentResolver resolver = context.getContentResolver();
            String hint = resolver.getType(uri);
            try (Cursor c = resolver.query(uri, new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                    null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int display = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int bytes = c.getColumnIndex(OpenableColumns.SIZE);
                    if (display >= 0 && !c.isNull(display)) name = safeName(c.getString(display));
                    if (bytes >= 0 && !c.isNull(bytes)) size = c.getLong(bytes);
                }
            }
            mime = ShareFilePolicy.type(name, hint == null ? batch.hint() : hint);
            if (!selection) {
                if (mime.isEmpty() || size > MAX_BYTES) return null;
                return legacyCopy(context, uri, name, mime, size);
            }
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
            return selection ? inbox.issue(batch, "", name, mime, size, location.isEmpty() ? "expired" : "denied") : null;
        }
    }

    static InputStream read(Context context, String ref) throws IOException {
        return inbox.consume(owner(context), ref, location -> {
            Uri uri = Uri.parse(location);
            if (!permitted(context, uri)) throw new IOException("Grant expired");
            return context.getContentResolver().openInputStream(uri);
        });
    }

    static void discard(String owner, String id, List<String> refs) { inbox.revoke(owner, id, refs); }

    /** Only a pre-intake web client asks for the original cache descriptor. */
    private static JSONObject legacyCopy(Context context, Uri uri, String name, String mime, long size)
            throws IOException, JSONException {
        File dir = new File(context.getCacheDir(), "shared");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cache unavailable");
        File target = new File(dir, UUID.randomUUID() + "-" + name);
        long written = 0;
        try (InputStream in = ShareFilePolicy.open(context.getContentResolver().openInputStream(uri), mime, size);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                written += read;
            }
        } catch (IOException | RuntimeException failure) {
            target.delete();
            throw failure;
        }
        return new JSONObject().put("path", target.getAbsolutePath()).put("name", name)
            .put("mime", mime).put("size", written);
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
