import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {createReadStream} from 'node:fs';
import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';

const [apk, serial] = process.argv.slice(2);
const sdk = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT;
const appId = 'io.github.mymayankyadav.lemma';
const expectedOrigin = 'https://localhost';
const expectedPath = '/lemma/';

assert(apk && serial && sdk, 'Usage with ANDROID_HOME set: node scripts/verify-community-android.mjs <apk> <emulator-serial>');
const sources = JSON.parse(await readFile(`${apk}.sources.json`, 'utf8'));
for (const key of ['android', 'upstreamWeb']) {
  assert.match(sources[key], /^[a-f0-9]{40}$/u, `Source commit for ${key}`);
}

function run(command, ...args) {
  return execFileSync(command, args, {encoding: 'utf8', timeout: 120_000}).trim();
}

function adb(...args) {
  return run(join(sdk, 'platform-tools', 'adb'), '-s', serial, ...args);
}

async function inspectDocument(port, page) {
  const path = new URL(page.webSocketDebuggerUrl).pathname;
  const socket = new WebSocket(`ws://127.0.0.1:${port}${path}`);
  const request = {
    id: 1,
    method: 'Runtime.evaluate',
    params: {
      expression: `({url: location.href, origin: location.origin, pathname: location.pathname, search: location.search,
        secure: isSecureContext, ready: document.readyState,
        mounted: Boolean(document.getElementById('root')?.childElementCount)})`,
      returnByValue: true,
    },
  };

  let timer;
  try {
    return await new Promise((resolve, reject) => {
      timer = setTimeout(() => reject(new Error('Timed out inspecting the WebView document')), 5_000);
      socket.addEventListener('open', () => socket.send(JSON.stringify(request)), {once: true});
      socket.addEventListener('error', () => reject(new Error('Could not connect to the WebView debugger')), {once: true});
      socket.addEventListener('message', ({data}) => {
        try {
          const reply = JSON.parse(data);
          if (reply.id !== request.id) return;
          const document = reply.result?.result?.value;
          assert(document, `WebView evaluation failed: ${data}`);
          resolve(document);
        } catch (error) {
          reject(error);
        }
      });
    });
  } finally {
    clearTimeout(timer);
    socket.close();
  }
}

async function waitForApp(port) {
  const deadline = Date.now() + 60_000;
  let detail = 'No WebView page found';
  while (Date.now() < deadline) {
    try {
      const response = await fetch(`http://127.0.0.1:${port}/json/list`, {signal: AbortSignal.timeout(2_000)});
      assert(response.ok, `WebView discovery returned ${response.status}`);
      const targets = await response.json();
      const page = targets.find(target => target.type === 'page' && target.webSocketDebuggerUrl);
      if (page) {
        const document = await inspectDocument(port, page);
        detail = JSON.stringify(document);
        if (document.origin === expectedOrigin && document.pathname === expectedPath && document.search === '' &&
            document.secure && document.ready === 'complete' && document.mounted) {
          return document;
        }
      }
    } catch (error) {
      detail = error.message;
    }
    await delay(500);
  }
  throw new Error(`Lemma did not render at ${expectedOrigin}${expectedPath}. Last observation: ${detail}`);
}

const emulator = ['ro.kernel.qemu', 'ro.boot.qemu'].some(prop => adb('shell', 'getprop', prop) === '1');
assert(emulator, 'Select a disposable Android emulator');
const aapt = join(sdk, 'build-tools', '36.0.0', 'aapt');
const badging = run(aapt, 'dump', 'badging', apk);
const packageName = /^package: name='([^']+)'/m.exec(badging)?.[1];
assert.equal(packageName, appId, 'APK application ID');
const permissions = run(aapt, 'dump', 'permissions', apk);
assert(!permissions.includes('android.permission.PACKAGE_USAGE_STATS'), 'Community must not request Usage Access');
assert(!permissions.includes('android.permission.health.'), 'Community must not request Health Connect access');

const installation = adb('install', apk);
assert.match(installation, /(?:^|\n)Success$/u, 'APK installation');
const installedPath = adb('shell', 'pm', 'path', packageName);
assert.match(installedPath, /^package:\/data\/app\//u, 'Installed application path');
const launch = adb('shell', 'am', 'start', '-W', '-n', `${packageName}/.MainActivity`, '--ez', 'lemmaTypeaheadLab', 'true');
assert.match(launch, /^Status: ok\r?$/mu, 'Activity launch');
const pid = adb('shell', 'pidof', packageName);
assert.match(pid, /^\d+$/u, 'Lemma process ID');

const port = adb('forward', 'tcp:0', `localabstract:webview_devtools_remote_${pid}`);
assert.match(port, /^\d+$/u, 'ADB WebView forwarding port');
try {
  const webView = await waitForApp(port);
  const hash = createHash('sha256');
  for await (const bytes of createReadStream(apk)) hash.update(bytes);
  console.log(JSON.stringify({
    sources,
    packageName,
    installedPath,
    apkSha256: hash.digest('hex'),
    emulator: {
      serial,
      sdk: adb('shell', 'getprop', 'ro.build.version.sdk'),
      fingerprint: adb('shell', 'getprop', 'ro.build.fingerprint'),
    },
    webView,
  }, null, 2));
} finally {
  adb('forward', '--remove', `tcp:${port}`);
}
