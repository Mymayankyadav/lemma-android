// Closes the emulator before anything of Lemma's is on it, and proves it. In this order, each step or a stop:
//   1. the emulator's way out: its own firewall refuses everything but two ports of this runner (the server name's proxy
//      and the fixture site), for every program on it: web pages, both browser engines, name services, Play services;
//   2. the app's server name means this runner, and this run's authority is trusted there (in memory, gone with the emulator);
//   3. proof as root and as an ordinary app, by native code and by a WebView: the server name answers with this run's code,
//      and the project's real address, other public addresses and other ports of the runner are refused;
//   4. the walk's app is installed, not started, and the same proof runs as the app's own user.
//   node walk/signed-in/emulator.mjs --serial emulator-5554 --work <folder> --apk <folder with the two packages>
// It writes <folder>/closed.json last; walk.mjs starts the app only with that file, and checks the firewall again.
import {existsSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {CORE_HOST, EMULATOR_HOST, FIXTURE_PORT, PACKAGE, TEST_PACKAGE, CLASSES, main, option, stop} from './lib.mjs';
import {asRoot, device, quote} from './device.mjs';

const FOLDER = '/data/local/tmp/lemma-walk';
const CHAIN = 'lemma_walk';
const PROBE = `${CLASSES}.walk.WalkProbe`;
export const PROXY_PORT = 443;

/** What must be refused. The project's real addresses come last, after everything that is not the project's. */
export const outside = real => ['tcp:1.1.1.1:443', 'tcp:8.8.8.8:853', 'udp:1.1.1.1:443', 'udp:8.8.8.8:53', 'udp:10.0.2.3:53', 'tcp:2606:4700:4700::1111:443',
  'name:example.com', `tcp:${EMULATOR_HOST}:54321`, ...real.map(address => `tcp:${address}:443`)];

/** The firewall, for "sh" on the emulator. The new chain is complete before it goes to the front. */
export function firewall(ports = [PROXY_PORT, FIXTURE_PORT]) {
  return ['set -e',
    ...['iptables', 'ip6tables'].map(tool => `${tool} -w -N ${CHAIN} 2>/dev/null || ${tool} -w -F ${CHAIN}`),
    ...['iptables', 'ip6tables'].map(tool => `${tool} -w -A ${CHAIN} -o lo -j ACCEPT`),
    ...ports.map(port => `iptables -w -A ${CHAIN} -d ${EMULATOR_HOST} -p tcp --dport ${port} -j ACCEPT`),
    // adb's own connection, on images where it arrives over the emulated network.
    `iptables -w -A ${CHAIN} -d ${EMULATOR_HOST} -p tcp --sport 5555 -j ACCEPT`,
    // Neighbour discovery stays on the emulated wire; without it Android gives the whole network up.
    ...[133, 135, 136].map(type => `ip6tables -w -A ${CHAIN} -p icmpv6 --icmpv6-type ${type} -j ACCEPT`),
    ...['iptables', 'ip6tables'].map(tool => `${tool} -w -A ${CHAIN} -j REJECT`),
    ...['iptables', 'ip6tables'].map(tool => `${tool} -w -D OUTPUT -j ${CHAIN} 2>/dev/null || true; ${tool} -w -I OUTPUT 1 -j ${CHAIN}`),
  ].join('\n');
}

/** Why "iptables -S" and "ip6tables -S" do not show the emulator closed; empty when they do. */
export function firewallProblems(v4, v6, ports = [PROXY_PORT, FIXTURE_PORT]) {
  const problems = [];
  const allowed4 = [/^-o lo$/, ...ports.map(port => new RegExp(`^-d ${EMULATOR_HOST.replaceAll('.', '\\.')}/32 -p tcp( -m tcp)? --dport ${port}$`)),
    new RegExp(`^-d ${EMULATOR_HOST.replaceAll('.', '\\.')}/32 -p tcp( -m tcp)? --sport 5555$`)];
  const allowed6 = [/^-o lo$/, /^-p (ipv6-)?icmp(v6)?( -m icmp6)? --icmpv6-type (133|135|136)$/];
  for (const [tool, text, allowed] of [['iptables', v4, allowed4], ['ip6tables', v6, allowed6]]) {
    const lines = String(text).split('\n').map(line => line.trim());
    if (lines.find(line => line.startsWith('-A OUTPUT ')) !== `-A OUTPUT -j ${CHAIN}`) problems.push(`${tool}: the walk's chain is not first in OUTPUT`);
    const chain = lines.filter(line => line.startsWith(`-A ${CHAIN} `)).map(line => line.slice(`-A ${CHAIN} `.length));
    if (!/^-j REJECT\b/.test(chain.at(-1) ?? '')) problems.push(`${tool}: the walk's chain does not end by refusing everything`);
    for (const rule of chain.slice(0, -1)) {
      const open = /^(.*) -j ACCEPT$/.exec(rule)?.[1];
      if (open === undefined || !allowed.some(form => form.test(open))) problems.push(`${tool}: unexpected rule "${rule}"`);
    }
  }
  return problems;
}
/** Packets the last rule of the chain refused ("iptables -L -v -x -n"). */
export const refusedPackets = listing => Number(String(listing).split('\n').map(line => line.trim()).filter(line => /\bREJECT\b/.test(line)).at(-1)?.split(/\s+/)[0] ?? NaN);

/** The name and the trust, for "sh" on the emulator, in the mount view of init and of the processes every app comes from. */
export const nameAndTrust = authority => `set -e
D=${FOLDER}
printf '127.0.0.1 localhost\\n::1 ip6-localhost\\n${EMULATOR_HOST} ${CORE_HOST}\\n' > $D/hosts
mkdir -p $D/cacerts
cp /apex/com.android.conscrypt/cacerts/* $D/cacerts/
cp $D/authority.pem $D/cacerts/${authority}
chown -R root:root $D/cacerts $D/hosts
chmod 755 $D/cacerts
chmod 644 $D/cacerts/* $D/hosts
chcon u:object_r:system_file:s0 $D/hosts
chcon -R u:object_r:system_security_cacerts_file:s0 $D/cacerts
SEEN=
for P in 1 $$ $(pidof netd) $(pidof zygote64) $(pidof zygote) $(pidof webview_zygote); do
  VIEW=$(readlink /proc/$P/ns/mnt)
  case "$SEEN" in *"$VIEW"*) continue ;; esac
  SEEN="$SEEN $VIEW"
  nsenter --mount=/proc/$P/ns/mnt -- /system/bin/mount --bind $D/hosts /system/etc/hosts
  nsenter --mount=/proc/$P/ns/mnt -- /system/bin/mount --bind $D/cacerts /apex/com.android.conscrypt/cacerts
  nsenter --mount=/proc/$P/ns/mnt -- grep -q ${CORE_HOST} /system/etc/hosts
  nsenter --mount=/proc/$P/ns/mnt -- ls /apex/com.android.conscrypt/cacerts/${authority} > /dev/null
done
# A second opinion on names (Private DNS) and a check page on the internet have nothing to talk to here.
settings put global private_dns_mode off
settings put global captive_portal_mode 0
settings put global captive_portal_detection_enabled 0
settings delete global http_proxy > /dev/null
settings put global verifier_verify_adb_installs 0`;

/** What is wrong with one look from inside (WalkProbe's line); empty when the emulator is closed for that user. */
export function probeProblems(said, {nonce, places, web = false}) {
  if (!said) return ['it gave no answer'];
  const problems = [];
  const code = text => { try { return JSON.parse(text).walk; } catch { return undefined; } };
  if (said.failure) problems.push(`the server name did not answer: ${said.failure}`);
  else {
    if (said.address !== EMULATOR_HOST) problems.push(`the server name means ${said.address}, not this runner (${EMULATOR_HOST})`);
    if (code(said.answer) !== nonce) problems.push('the server name answered, but not with this run\'s code');
  }
  for (const place of places) {
    const result = said.outside?.[place];
    if (result === undefined) problems.push(`${place} was not tried`);
    else if (!result.startsWith('refused')) problems.push(`${place} was not refused (${result})`);
  }
  if (web) {
    if (code(said.web?.text) !== nonce) problems.push(`a WebView did not get this run's code from the server name (${said.web?.refused ?? 'other text'})`);
    if (said.web?.online !== true) problems.push('a WebView calls itself offline, so the app would show its offline state');
    if (!said.webOutside?.refused) problems.push('a WebView loaded a page from outside');
    if (said.connected !== true) problems.push('Android has no active network');
  }
  return problems;
}
export const probeLine = text => { const line = /WALK_PROBE (\{.*\})/.exec(text)?.[1]; try { return line ? JSON.parse(line) : null; } catch { return null; } };
export const instrumentLine = text => { const line = /INSTRUMENTATION_RESULT: walk=(\{.*\})/.exec(text)?.[1]; try { return line ? JSON.parse(line) : null; } catch { return null; } };

export const firewallNow = d => firewallProblems(d.sh('iptables -w -S'), d.sh('ip6tables -w -S'));

function script(d, name, text) {
  try { return d.adb(['shell', `cat > ${FOLDER}/${name}.sh && sh ${FOLDER}/${name}.sh`], {input: text}); }
  catch (error) { stop(`${name}: the emulator refused a step: ${String(error.stderr || error.stdout || error.message).trim().split('\n').slice(-4).join(' / ')}. The app was not started.`); }
}

/** One proof: refused places really met the firewall (its counter rose), and nothing is wrong in the answer. */
function prove(d, who, look, expected) {
  const count = () => refusedPackets(d.sh(`iptables -w -L ${CHAIN} -v -x -n`));
  const before = count();
  let said, failure = '';
  try { said = look(); } catch (error) { failure = String(error.stderr || error.stdout || error.message).trim().split('\n').slice(-3).join(' / '); }
  const problems = probeProblems(said, expected);
  const wanted = expected.places.filter(place => /^(tcp|udp):[\d.]+:\d+$/.test(place)).length;
  if (!(count() - before >= wanted)) problems.push(`the emulator's own firewall refused ${count() - before} packets, at least ${wanted} were expected`);
  if (problems.length) stop(`the emulator is not closed for ${who}: ${problems.join('; ')}${failure ? ` (${failure})` : ''}. The app was not started.`);
  console.log(`emulator: closed for ${who}; the server name answers with this run's code`);
  return said;
}

export async function prepare(serial, work, packages) {
  const state = JSON.parse(readFileSync(join(work, 'state.json'), 'utf8')), {real} = JSON.parse(readFileSync(join(work, 'outside.json'), 'utf8'));
  const proof = join(work, 'closed.json');
  rmSync(proof, {force: true});
  for (const file of ['lemma-walk.apk', 'lemma-walk-tests.apk']) if (!existsSync(join(packages, file))) stop(`${join(packages, file)} is missing (walk/signed-in/apk.sh builds it)`);
  if (state.port !== PROXY_PORT) stop(`the proxy listens on ${state.port}; the emulator needs it on ${PROXY_PORT} (stack.mjs up --port ${PROXY_PORT})`);
  const d = device(serial);
  await asRoot(d);
  if (d.quiet(`pm path ${PACKAGE}`)) stop('Lemma is already on this emulator. The walk needs a fresh one, closed before the app arrives.');

  d.sh(`rm -rf ${FOLDER} && mkdir -p ${FOLDER} && chmod 755 ${FOLDER}`);
  script(d, 'firewall', firewall());
  const wrong = firewallNow(d);
  if (wrong.length) stop(`the emulator's firewall is not in place: ${wrong.join('; ')}. The app was not started.`);
  console.log('emulator: its way out is refused');
  d.adb(['push', state.tls.ca, `${FOLDER}/authority.pem`]);
  d.adb(['push', join(packages, 'lemma-walk-tests.apk'), `${FOLDER}/tests.apk`]);
  d.sh(`chmod 644 ${FOLDER}/tests.apk`);
  script(d, 'name-and-trust', nameAndTrust(state.tls.androidName));

  const places = outside(real), expected = {nonce: state.nonce, places};
  const program = `env CLASSPATH=${FOLDER}/tests.apk app_process / ${PROBE} ${CORE_HOST} ${quote(places.join(','))} 2>&1`;
  const looks = {root: prove(d, 'root', () => probeLine(d.sh(program, {timeout: 180_000})), expected)};
  d.adb(['install', '-r', '-g', '-t', join(packages, 'lemma-walk-tests.apk')], {timeout: 300_000});
  looks.ordinaryApp = prove(d, 'an ordinary app', () => instrumentLine(d.sh(`am instrument -w -e server ${CORE_HOST} -e places ${quote(places.join(','))} -e page https://example.com/ ` +
    `${TEST_PACKAGE}/${CLASSES}.walk.WalkProbeInstrumentation`, {timeout: 240_000})), {...expected, web: true});

  d.adb(['install', '-r', '-g', '-t', join(packages, 'lemma-walk.apk')], {timeout: 900_000});
  const uid = new RegExp(`package:${PACKAGE.replaceAll('.', '\\.')} uid:(\\d+)`).exec(d.sh(`pm list packages -U ${PACKAGE}`))?.[1];
  if (!uid) stop('Android names no user for the installed app, so the walk cannot look as that user. The app was not started.');
  // Android holds back the network of an app that is not open; the look needs the answer an open app gets.
  d.quiet(`cmd deviceidle tempwhitelist -d 180000 ${PACKAGE}`);
  looks.app = prove(d, `the app's own user (${uid})`, () => probeLine(d.sh(`su ${uid} ${program}`, {timeout: 180_000})), expected);
  if (d.quiet(`pidof ${PACKAGE}`)) stop('the app started by itself before the proof was complete');
  if (looks.app.outside === undefined || firewallNow(d).length) stop('the emulator\'s firewall changed during the proof. The app was not started.');
  writeFileSync(proof, JSON.stringify({nonce: state.nonce, serial, uid, at: new Date().toISOString(), looks}, null, 1));
  console.log(`emulator: the app is installed and not started; proof in ${proof}`);
}

if (import.meta.url === `file://${process.argv[1]}`) await main(() =>
  prepare(option('serial') ?? stop('name the emulator with --serial'), resolve(option('work', 'build/signed-in')), resolve(option('apk', 'build/signed-in/apk'))));
