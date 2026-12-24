import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync} from 'node:fs';
import {homedir, tmpdir} from 'node:os';
import {dirname, join, resolve} from 'node:path';
import test from 'node:test';

// Runs the real ShareIntake on the host. The Android types it touches are replaced by these stand-ins.
const root = resolve(import.meta.dirname, '../..');
const main = join(root, 'android/app/src/main/java/io/github/mymayankyadav/lemma');
function sessionSection() {
  const plugin = readFileSync(join(main, 'LemmaNativePlugin.java'), 'utf8');
  const from = plugin.indexOf('    // ---- session ---'), to = plugin.indexOf('    // ---- Money: ', from);
  assert(from > 0 && to > from, 'The session section of LemmaNativePlugin moved');
  return plugin.slice(from, to);
}
const standIns = {
  'android/app/Activity.java': 'package android.app; public class Activity extends android.content.Context { public Activity() { super(""); } protected void onCreate(android.os.Bundle state) {} public android.content.Intent getIntent() { return null; } public void finish() {} public <T> T getSystemService(Class<T> type) { return null; } }',
  'android/app/KeyguardManager.java': 'package android.app; public class KeyguardManager { public boolean isDeviceLocked() { return false; } public boolean isKeyguardLocked() { return false; } }',
  'android/content/ClipData.java': `package android.content; import android.net.Uri; import java.util.List;
    public class ClipData { private final List<Uri> items; public ClipData(Uri... items) { this.items = new java.util.ArrayList<>(List.of(items)); }
    public static ClipData newRawUri(String label, Uri uri) { return new ClipData(uri); } public void addItem(Item item) { items.add(item.getUri()); }
    public int getItemCount() { return items.size(); } public Item getItemAt(int i) { return new Item(items.get(i)); }
    public record Item(Uri uri) { public Uri getUri() { return uri; } public Intent getIntent() { return null; } } }`,
  'android/content/ContentResolver.java': `package android.content; import android.database.Cursor; import android.net.Uri; import java.io.*; import java.util.*;
    public class ContentResolver { public final Map<String, Shared> files = new HashMap<>(); public Runnable onQuery;
    public static class Shared { public String name, type; public byte[] bytes; public boolean readable = true; }
    public Shared file(String path, String name, String type, String body) { Shared file = new Shared(); file.name = name; file.type = type;
      file.bytes = body.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1); files.put("content://docs/" + path, file); return file; }
    private Shared open(Uri uri) { Shared file = files.get(uri.toString()); if (file == null || !file.readable) throw new SecurityException(); return file; }
    public String getType(Uri uri) { return files.containsKey(uri.toString()) ? files.get(uri.toString()).type : null; }
    public Cursor query(Uri uri, String[] columns, String a, String[] b, String c) { Shared file = open(uri); if (onQuery != null) onQuery.run(); return new Cursor(file.name, file.bytes.length); }
    public InputStream openInputStream(Uri uri) throws IOException { return new ByteArrayInputStream(open(uri).bytes); }
    public Descriptor openAssetFileDescriptor(Uri uri, String mode) { return null; }
    public interface Descriptor extends AutoCloseable { long getLength(); void close() throws IOException; } }`,
  'android/content/Context.java': `package android.content; import android.net.Uri; import java.io.File;
    public class Context { public final ContentResolver resolver = new ContentResolver(); private final String cache; public Context(String cache) { this.cache = cache; }
    public ContentResolver getContentResolver() { return resolver; } public File getCacheDir() { return new File(cache); } public String getPackageName() { return "app"; }
    public Preferences getSharedPreferences(String name, int mode) { return new Preferences(); } public static final int MODE_PRIVATE = 0; public void revokeUriPermission(Uri uri, int flags) {}
    public static class Preferences { public Preferences edit() { return this; } public Preferences clear() { return this; } public void apply() {} }
    public int checkUriPermission(Uri uri, int pid, int uid, int flags) { var file = resolver.files.get(uri.toString()); return file != null && file.readable ? 0 : -1; } }`,
  'android/content/Intent.java': `package android.content; import java.util.*;
    public class Intent { public static final String ACTION_SEND = "send", ACTION_SEND_MULTIPLE = "send-multiple", EXTRA_STREAM = "stream", EXTRA_TEXT = "text", EXTRA_SUBJECT = "subject";
    public static final int FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY = 1, FLAG_GRANT_READ_URI_PERMISSION = 2;
    public static final String ACTION_MAIN = "main", ACTION_VIEW = "view";
    private int flags; private String mime = "*/*"; private android.net.Uri data;
    public Intent(String action, android.net.Uri data) { this(action); this.data = data; }
    public Intent setType(String value) { mime = value; return this; } public Intent setFlags(int bits) { flags = bits; return this; }
    public Intent addFlags(int bits) { flags |= bits; return this; } public void setClipData(ClipData value) { clip = value; }
    public Intent putExtra(String name, Object value) { return extra(name, value); }
    public Intent putParcelableArrayListExtra(String name, ArrayList<?> value) { return extra(name, value); }
    private final String action; private final Map<String, Object> extras = new HashMap<>(); public ClipData clip; public Intent(String action) { this.action = action; }
    public Intent extra(String name, Object value) { extras.put(name, value); return this; } public String getAction() { return action; } public int getFlags() { return flags; }
    public String getType() { return mime; } public android.net.Uri getData() { return data; } public ClipData getClipData() { return clip; }
    public boolean hasExtra(String name) { return extras.containsKey(name); } public Map<String, Object> getExtras() { return extras; }
    public CharSequence getCharSequenceExtra(String name) { return (CharSequence) extras.get(name); } public String getStringExtra(String name) { return (String) extras.get(name); } }`,
  'android/content/pm/PackageManager.java': 'package android.content.pm; public class PackageManager { public static final int PERMISSION_GRANTED = 0; }',
  'android/database/Cursor.java': `package android.database;
    public record Cursor(String name, long size) implements AutoCloseable { public void close() {} public boolean moveToFirst() { return true; }
    public int getColumnIndex(String column) { return column.equals("name") ? 0 : 1; } public boolean isNull(int column) { return false; }
    public String getString(int column) { return name; } public long getLong(int column) { return size; } }`,
  // The authority is what follows the slashes, decoded, as in Android.
  'android/net/Uri.java': `package android.net; public record Uri(String value) { public static Uri parse(String value) { return new Uri(value); }
    public String toString() { return value; } public String getScheme() { int end = value.indexOf(':'); return end < 0 ? null : value.substring(0, end); }
    public String getEncodedAuthority() { return java.net.URI.create(value).getRawAuthority(); }
    public String getEncodedPath() { return java.net.URI.create(value).getRawPath(); }
    public String getAuthority() { int start = value.indexOf("://"); return start < 0 ? null
      : java.net.URLDecoder.decode(value.substring(start + 3).split("[/?#]", 2)[0].replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8); } }`,
  'android/os/Bundle.java': 'package android.os; public class Bundle {}',
  'io/github/mymayankyadav/lemma/browser/mini/MiniWatchNotice.java': `package io.github.mymayankyadav.lemma.browser.mini;
    import android.content.*; import java.util.UUID; public class MiniWatchNotice {
    public static UUID takeRequest(Intent intent) { return null; }
    public static Intent intent(Context context, Class<?> type, UUID request) { return new Intent(Intent.ACTION_MAIN); } }`,
  'android/os/Process.java': 'package android.os; public class Process { public static int myPid() { return 1; } public static int myUid() { return 1; } }',
  'android/os/SystemClock.java': 'package android.os; public class SystemClock { private static long now; public static long elapsedRealtime() { return now += 10_000; } }',
  'android/provider/OpenableColumns.java': 'package android.provider; public class OpenableColumns { public static final String DISPLAY_NAME = "name", SIZE = "size"; }',
  // The real setSession, clearSession and clearAccountSurfaces, so that a sign-in here clears what it clears in the app.
  'io/github/mymayankyadav/lemma/LemmaNativePlugin.java': `package io.github.mymayankyadav.lemma; import android.content.*; import android.net.Uri; import java.io.File;
    class LemmaNativePlugin { static void signal(String event) {} private final Context context; LemmaNativePlugin(Context context) { this.context = context; }
    Context getContext() { return context; } void clearMoneyUnlock() {} @interface PluginMethod {}
    ${sessionSection()} }`,
  'io/github/mymayankyadav/lemma/Surfaces.java': `package io.github.mymayankyadav.lemma; import android.content.Context; import android.net.Uri; import java.io.File; import java.util.*;
    class PluginCall { final Map<String, Object> data = new HashMap<>(); boolean resolved; PluginCall with(String name, Object value) { data.put(name, value); return this; }
      String getString(String name, String other) { return data.containsKey(name) ? (String) data.get(name) : other; } Long getLong(String name, Long other) { return other; }
      void resolve() { resolved = true; } void reject(String message) { throw new AssertionError(message); } }
    class TimerController { static void clear(Context context) {} } class Reminders { static void reset(Context context) {} } class MoneyIntake { static void clear(Context context) {} }
    class CalendarSync { static void removeAll(Context context) {} } class PendingActions { static void adoptUnowned(Context context, String owner, String device) {} }
    class Exports { static final String DIR = "exports"; static boolean clearCache(File directory, java.util.function.Consumer<File> revoke) { return true; } }
    class FileProvider { static Uri getUriForFile(Context context, String authority, File file) { return null; } }`,
  'io/github/mymayankyadav/lemma/MainActivity.java': 'package io.github.mymayankyadav.lemma; class MainActivity extends android.app.Activity { static void open(android.content.Context context, android.content.Intent request) {} boolean acceptsShares() { return true; } }',
  'io/github/mymayankyadav/lemma/SessionStore.java': `package io.github.mymayankyadav.lemma; import android.content.Context; class SessionStore { static Session session;
    static Session load(Context context) { return session; } static void save(Context context, Session next) { session = next; } static void clear(Context context) { session = null; }
    static class Session { final String ownerId, accessToken; Session(String url, String key, String token, long expiresAt, String owner, String device) { ownerId = owner; accessToken = token; }
    String authSessionId() { return accessToken; } } }`,
};

function jsonJar() {
  const cache = join(process.env.GRADLE_USER_HOME || join(homedir(), '.gradle'),
    'caches/modules-2/files-2.1/org.json/json/20240303');
  const jar = process.env.A49_JSON_JAR || readdirSync(cache).map(dir => join(cache, dir, 'json-20240303.jar')).find(existsSync);
  assert(jar, 'Resolve the existing Android unit test dependencies first.');
  const sha = createHash('sha256').update(readFileSync(jar)).digest('hex');
  const metadata = readFileSync(join(root, 'android/gradle/verification-metadata.xml'), 'utf8');
  assert(metadata.includes('sha256 value="' + sha + '"'), 'Unverified JSON library');
  return jar;
}

function run() {
  const work = mkdtempSync(join(tmpdir(), 'a49-intake-'));
  try {
    const jar = jsonJar(), classes = join(work, 'classes');
    const sources = Object.entries(standIns).map(([path, body]) => {
      const file = join(work, 'src', path);
      mkdirSync(dirname(file), {recursive: true});
      writeFileSync(file, body);
      return file;
    });
    execFileSync('javac', ['-cp', jar, '-d', classes, ...sources, join(main, 'ShareIntake.java'),
      join(main, 'LemmaEntrance.java'), join(main, 'LemmaSearchShortcut.java'),
      ...['ShareFilePolicy', 'ShareInbox', 'ShareIntakeAdapter'].map(name => join(main, 'bridge', name + '.java')),
      join(import.meta.dirname, 'fixtures/a49/ShareIntakeRun.java')]);
    const out = JSON.parse(execFileSync('java', ['-cp', classes + ':' + jar,
      'io.github.mymayankyadav.lemma.ShareIntakeRun', join(work, 'cache')], {encoding: 'utf8'}));
    out.cached = readdirSync(join(work, 'cache/shared')).length;
    return out;
  } finally {
    rmSync(work, {recursive: true, force: true});
  }
}

const out = run();
test('the external entrance forwards read-only files and allowlisted links exactly once', () => {
  assert.deepEqual(out.entrance, {single: true, multiple: true, refused: true, links: true});
});

const files = share => share.files.map(({name, mime, size}) => ({name, mime, size}));

test('without file intake a share arrives as Android sent it', () => {
  assert.equal(out.statement.length, 1);
  assert.equal(out.statement[0].kind, 'file');
  assert.deepEqual(files(out.statement[0]), [{name: 'statement.csv', mime: 'application/vnd.ms-excel', size: 16}]);
  assert.deepEqual(files(out.several[0]), [
    {name: 'handout.pdf', mime: 'application/pdf', size: 13}, {name: 'scan.pdf', mime: 'application/pdf', size: 19}]);
  // One file that cannot be read drops the whole share, and leaves no copy behind.
  assert.deepEqual(out.unreadable, []);
  // A file that Lemma offers to other apps is not a share.
  assert.deepEqual(out.own, []);
  assert.equal(out.cached, 4);
  assert.deepEqual(out.link, [{kind: 'text', text: 'https://example.test/page', subject: 'Page'}]);
  assert.deepEqual(files(out.beforeSignIn[0]), [{name: 'handout.pdf', mime: 'application/pdf', size: 13}]);
  assert.deepEqual(out.again, []);
});

test('a share waits through sign-in for its own account', () => {
  assert.deepEqual(out.accounts, {signedOut: 'A note | handout.pdf', sameAccount: 'handout.pdf', renewed: 'handout.pdf',
    otherAccount: '', otherAccountHolds: false, switched: '', switchedHolds: false});
  assert.deepEqual(out.accountsWithIntake, {signedOut: 'A note | handout.pdf ready', sameAccount: 'handout.pdf ready',
    renewed: 'handout.pdf ready', otherAccount: '', otherAccountHolds: false, switched: '', switchedHolds: false});
  assert.equal(out.endedReference, true);
  assert.deepEqual(out.overtaken, []);
  assert.equal(out.afterOvertaken, 'handout.pdf');
  assert.equal(out.lockedCopy, 'handout.pdf');
  assert.deepEqual(out.lockedCopyAgain, []);
});

test('without file intake any address that Android can open is delivered, except a file of Lemma itself', () => {
  assert.deepEqual(out.addresses, {
    'content://95@docs/item/9': 'handout.pdf, handout.pdf', 'content://docs/chapter one.pdf': 'handout.pdf, handout.pdf',
    'content://docs/a[1].pdf': 'handout.pdf, handout.pdf', 'content://docs/100%.pdf': 'handout.pdf, handout.pdf',
    'content://docs/chapter#2': 'handout.pdf, handout.pdf', 'content://docs': 'handout.pdf, handout.pdf',
    'content://app.fileprovider/export': '', 'content://0@app.fileprovider/export': '', 'content://app%2Efileprovider/export': '',
    'content://10%40app.fileprovider/export': '', 'content://App.FileProvider/export': '',
    'content://app.fileprovider/export#1': '', 'file:///data/export': ''});
});

test('a share that Android restarts Lemma with is not lost', () => {
  assert.deepEqual(out.restart, {files: 'handout.pdf, statement.csv', filesHold: false, text: 'A note', textHold: false,
    unknown: '', unknownHold: false, filesWithIntake: 'shared expired', textWithIntake: 'A note', unknownWithIntake: 'shared expired',
    alive: 'handout.pdf, statement.csv'});
});

test('a file that ClipData repeats is delivered once, also when it cannot be read', () => {
  assert.equal(out.mirrored.length, 1);
  assert.deepEqual(out.mirrored[0].references.map(({displayName, accessState, reason}) => ({displayName, accessState, reason})), [
    {displayName: 'shared', accessState: 'denied', reason: 'unreadable'},
    {displayName: 'handout.pdf', accessState: 'ready', reason: undefined}]);
  // The preview picture that comes with a shared link is not a file of the selection.
  assert.deepEqual(out.selectedLink, out.link);
  assert.equal(Object.hasOwn(out.mirrored[0], 'droppedCount'), false);
});

test('a lock while the provider answers keeps the selection for the next request', () => {
  assert.deepEqual(out.lockedAnswer, []);
  assert.equal(out.heldFiles, true);
  assert.equal(out.unlocked.length, 1);
  assert.deepEqual(out.unlocked[0].references.map(({displayName, accessState}) => ({displayName, accessState})),
    [{displayName: 'handout.pdf', accessState: 'ready'}]);
  assert.equal(out.replayed, true);
  assert.equal(out.read, '%PDF-1.7 page');
});
