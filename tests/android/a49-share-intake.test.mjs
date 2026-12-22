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
const standIns = {
  'android/app/Activity.java': 'package android.app; public class Activity extends android.content.Context { public Activity() { super(""); } public <T> T getSystemService(Class<T> type) { return null; } }',
  'android/app/KeyguardManager.java': 'package android.app; public class KeyguardManager { public boolean isDeviceLocked() { return false; } public boolean isKeyguardLocked() { return false; } }',
  'android/content/ClipData.java': `package android.content; import android.net.Uri; import java.util.List;
    public class ClipData { private final List<Uri> items; public ClipData(Uri... items) { this.items = List.of(items); }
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
    public int checkUriPermission(Uri uri, int pid, int uid, int flags) { var file = resolver.files.get(uri.toString()); return file != null && file.readable ? 0 : -1; } }`,
  'android/content/Intent.java': `package android.content; import java.util.*;
    public class Intent { public static final String ACTION_SEND = "send", ACTION_SEND_MULTIPLE = "send-multiple", EXTRA_STREAM = "stream", EXTRA_TEXT = "text", EXTRA_SUBJECT = "subject";
    public static final int FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY = 1, FLAG_GRANT_READ_URI_PERMISSION = 2;
    private final String action; private final Map<String, Object> extras = new HashMap<>(); public ClipData clip; public Intent(String action) { this.action = action; }
    public Intent extra(String name, Object value) { extras.put(name, value); return this; } public String getAction() { return action; } public int getFlags() { return 0; }
    public String getType() { return "*/*"; } public android.net.Uri getData() { return null; } public ClipData getClipData() { return clip; }
    public boolean hasExtra(String name) { return extras.containsKey(name); } public Map<String, Object> getExtras() { return extras; }
    public CharSequence getCharSequenceExtra(String name) { return (CharSequence) extras.get(name); } public String getStringExtra(String name) { return (String) extras.get(name); } }`,
  'android/content/pm/PackageManager.java': 'package android.content.pm; public class PackageManager { public static final int PERMISSION_GRANTED = 0; }',
  'android/database/Cursor.java': `package android.database;
    public record Cursor(String name, long size) implements AutoCloseable { public void close() {} public boolean moveToFirst() { return true; }
    public int getColumnIndex(String column) { return column.equals("name") ? 0 : 1; } public boolean isNull(int column) { return false; }
    public String getString(int column) { return name; } public long getLong(int column) { return size; } }`,
  'android/net/Uri.java': 'package android.net; public record Uri(String value) { public static Uri parse(String value) { return new Uri(value); } public String toString() { return value; } }',
  'android/os/Process.java': 'package android.os; public class Process { public static int myPid() { return 1; } public static int myUid() { return 1; } }',
  'android/os/SystemClock.java': 'package android.os; public class SystemClock { private static long now; public static long elapsedRealtime() { return now += 10_000; } }',
  'android/provider/OpenableColumns.java': 'package android.provider; public class OpenableColumns { public static final String DISPLAY_NAME = "name", SIZE = "size"; }',
  'io/github/mymayankyadav/lemma/LemmaNativePlugin.java': 'package io.github.mymayankyadav.lemma; class LemmaNativePlugin { static void signal(String event) {} }',
  'io/github/mymayankyadav/lemma/MainActivity.java': 'package io.github.mymayankyadav.lemma; class MainActivity extends android.app.Activity { boolean acceptsShares() { return true; } }',
  'io/github/mymayankyadav/lemma/SessionStore.java': `package io.github.mymayankyadav.lemma; class SessionStore { static String owner = "";
    static Session load(android.content.Context context) { return owner.isEmpty() ? null : new Session(owner); }
    static class Session { final String ownerId; Session(String owner) { ownerId = owner; } String authSessionId() { return "session"; } } }`,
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
