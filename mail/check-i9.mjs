import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { basename, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const moduleDir = fileURLToPath(new URL('.', import.meta.url));
const code = /\.(?:java|kt|js|mjs|ts|tsx|xml)$/;
const ignored = new Set(['.git', '.gradle', 'build', 'node_modules', 'assets']);
const secret = /\b(?:MailCredential|password|readAccount|saveAccount)\b/i;
const exportsOrNetwork = /\b(?:WebView|JavascriptInterface|PluginMethod|JSONObject|JSONArray|HttpURLConnection|URLConnection|Log|Socket|putExtra|setResult|printStackTrace)\b/;
const consoleOrLogging = /\bSystem\s*\.\s*(?:out|err|console|getLogger)\b|\b(?:PrintStream|PrintWriter|Logger)\b|\b(?:print|println|printf|setDebug|setDebugOut)\s*\(/;
const mutation = /\b(?:READ_WRITE|Transport|SMTPTransport|setFlag|setFlags|appendMessages|copyMessages|moveMessages|expunge)\b/;
const outsideCredential = /\b(?:MailCredential|ImapReadClient|MailVault|AndroidMailKey)\b|lemma\.imsc\.mail\.v1/;
const authorized = new Set(['ImscMailActivity.java', 'MailCredential.java', 'MailVault.java', 'ImapReadClient.java', 'MailIndexSync.java']);

function sources(dir) {
  const entries = readdirSync(dir, { withFileTypes: true });
  return entries.flatMap(entry => {
    const path = join(dir, entry.name);
    if (entry.isDirectory() && !ignored.has(entry.name)) return sources(path);
    return entry.isFile() && code.test(entry.name) ? [path] : [];
  });
}

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

for (const path of sources(join(moduleDir, 'src/main'))) {
  const contents = readFileSync(path, 'utf8');
  const name = basename(path);
  assert(!mutation.test(contents), `Unexpected outbound or write-capable mail API in ${name}`);
  if (!secret.test(contents)) continue;
  assert(authorized.has(name), `Credential reference outside the native boundary in ${name}`);
  assert(!exportsOrNetwork.test(contents), `Unexpected credential egress surface in ${name}`);
  assert(!consoleOrLogging.test(contents), `Unexpected credential logging surface in ${name}`);
  assert(!/\bpublic\s+(?:(?:final|abstract|static|sealed|non-sealed)\s+)*(?:class|record|interface)\s+MailCredential\b/.test(contents),
    'The IMAP credential type must remain package-private');
}

const imap = readFileSync(join(moduleDir, 'src/main/java/io/github/mymayankyadav/lemma/mail/ImapReadClient.java'), 'utf8');
assert(/inbox\.open\(Folder\.READ_ONLY\)/.test(imap) && /message\.setPeek\(true\)/.test(imap),
  'IMAP must open read-only and use PEEK');
const authenticatedConnect = /store\.connect\(server\.hostname\(\),\s*server\.port\(\),\s*credential\.user,\s*new String\(credential\.password\)\);/;
assert(authenticatedConnect.test(imap) && !/\bpassword\b/i.test(imap.replace(authenticatedConnect, '')),
  'Only the IMAP connect call should materialize the credential for the provider');
const disabledDebug = /settings\.setProperty\("mail\.debug(?:\.auth)?",\s*"false"\);/g;
assert((imap.match(disabledDebug) || []).length === 2 && !/mail\.debug/.test(imap.replace(disabledDebug, '')),
  'IMAP protocol and authentication debug must remain disabled');

// Each dialog owns a separate Android window. The activity's capture flag cannot protect it.
const activity = readFileSync(join(moduleDir, 'src/main/java/io/github/mymayankyadav/lemma/mail/ImscMailActivity.java'), 'utf8');
const secureShow = /private static void showSecure\(AlertDialog dialog\)\s*\{\s*dialog\.getWindow\(\)\.addFlags\(WindowManager\.LayoutParams\.FLAG_SECURE\);\s*dialog\.show\(\);\s*\}/;
assert(secureShow.test(activity), 'Every native mail dialog must set FLAG_SECURE before display');
const dialogPaths = activity.replace(secureShow, '');
assert(!/\.show\(\)/.test(dialogPaths), 'Native mail dialog display must use the secure window helper');
assert((dialogPaths.match(/new AlertDialog\.Builder\(/g) || []).length
    === (dialogPaths.match(/\bshowSecure\(/g) || []).length,
  'Every native mail dialog must use the secure window helper');

const outsideSourceRoots = ['android/app/src/main', 'beta/host/src/main', 'beta/web', 'health/src/main', 'usage/src/main']
  .map(dir => join(moduleDir, '..', dir));
// Canary packages its own assets and the shared Community bridge scripts.
for (const dir of [
  'android/app/src/canary',
  'android/app/src/canary/assets',
  'android/app/src/community/assets',
  'bridge/native/src/main',
  'bridge/web',
]) {
  const root = join(moduleDir, '..', dir);
  if (existsSync(root)) outsideSourceRoots.push(root);
}
for (const root of outsideSourceRoots) {
  for (const path of sources(root)) {
    const contents = readFileSync(path, 'utf8');
    assert(!outsideCredential.test(contents),
      `IMSc credential storage or retrieval reference outside mail in ${path}`);
  }
}

console.log('I9 mail source boundary passed');
