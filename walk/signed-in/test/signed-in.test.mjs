// node --test walk/signed-in/test/*.test.mjs   No emulator, no Docker, no network.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {betaSwitches, publicKey} from '../check.mjs';
import {find, named, quote} from '../device.mjs';
import {firewall, firewallProblems, instrumentLine, nameAndTrust, outside, probeLine, probeProblems, refusedPackets} from '../emulator.mjs';
import {CORE_HOST, EMULATOR_HOST, SWITCHES} from '../lib.mjs';
import * as page from '../page.mjs';
import {nativeAccepts, statementFrame} from '../phone.mjs';
import {appCallback, linkIn, localHeaders, localPath, signInRequest} from '../proxy.mjs';
import {rules, rulesHold} from '../runner.mjs';
import {chosen, listProblems, readList} from '../screens.mjs';
import {EXCLUDED, OPEN_FUNCTIONS, config} from '../stack.mjs';
import {enrolStep, fingerprints, summary} from '../walk.mjs';

const read = name => readFileSync(new URL(name, import.meta.url), 'utf8');

// What "iptables -S" and "ip6tables -S" print once firewall() ran on Android 15.
const V4 = `-P INPUT ACCEPT
-P OUTPUT ACCEPT
-N lemma_walk
-N oem_out
-A OUTPUT -j lemma_walk
-A OUTPUT -j oem_out
-A lemma_walk -o lo -j ACCEPT
-A lemma_walk -d 10.0.2.2/32 -p tcp -m tcp --dport 443 -j ACCEPT
-A lemma_walk -d 10.0.2.2/32 -p tcp -m tcp --dport 8765 -j ACCEPT
-A lemma_walk -d 10.0.2.2/32 -p tcp -m tcp --sport 5555 -j ACCEPT
-A lemma_walk -j REJECT --reject-with icmp-port-unreachable`;
const V6 = `-P OUTPUT ACCEPT
-N lemma_walk
-A OUTPUT -j lemma_walk
-A OUTPUT -j oem_out
-A lemma_walk -o lo -j ACCEPT
-A lemma_walk -p ipv6-icmp -m icmp6 --icmpv6-type 133 -j ACCEPT
-A lemma_walk -p ipv6-icmp -m icmp6 --icmpv6-type 135 -j ACCEPT
-A lemma_walk -p ipv6-icmp -m icmp6 --icmpv6-type 136 -j ACCEPT
-A lemma_walk -j REJECT --reject-with icmp6-port-unreachable`;

test('the emulator counts as closed only with exactly the walk\'s rules, first and ending in a refusal', () => {
  assert.deepEqual(firewallProblems(V4, V6), []);
  const wrong = [
    [V4.replace('-A OUTPUT -j lemma_walk\n-A OUTPUT -j oem_out', '-A OUTPUT -j oem_out\n-A OUTPUT -j lemma_walk'), V6, /not first/],
    [V4.replace(/\n-A lemma_walk -j REJECT.*/, ''), V6, /does not end by refusing/],
    [V4.replace('--dport 8765', '--dport 54321'), V6, /unexpected rule/],
    [V4.replace('-d 10.0.2.2/32 -p tcp -m tcp --dport 443', '-p tcp -m tcp --dport 443'), V6, /unexpected rule/],
    [V4, V6.replace('--icmpv6-type 133', '--icmpv6-type 128'), /ip6tables: unexpected rule/],
    [V4, '-P OUTPUT ACCEPT', /ip6tables: the walk's chain is not first/],
    ['', '', /not first/],
  ];
  for (const [v4, v6, message] of wrong) assert.match(firewallProblems(v4, v6).join('; '), message);
});

test('the firewall is complete before it is used, for both address families', () => {
  const text = firewall();
  for (const tool of ['iptables', 'ip6tables']) {
    const refuse = text.search(new RegExp(`^${tool} -w -A lemma_walk -j REJECT`, 'm')), first = text.search(new RegExp(`${tool} -w -I OUTPUT 1 -j lemma_walk`));
    assert.ok(refuse > 0 && first > refuse, tool);
  }
  assert.doesNotMatch(text, /--dport 53\b/);
});

const nonce = '6d1f0f6e-3f3f-4d2a-9a57-7a1c5b1f0c11', places = outside(['203.0.113.7']);
const good = {address: EMULATOR_HOST, answer: JSON.stringify({walk: nonce}), outside: Object.fromEntries(places.map(place => [place, 'refused: ConnectException: x'])),
  web: {text: JSON.stringify({walk: nonce}), online: true}, webOutside: {refused: 'net::ERR_NAME_NOT_RESOLVED'}, connected: true, validated: false};

test('a look from inside passes only when the server name is this run and every outside place was tried and refused', () => {
  assert.deepEqual(probeProblems(good, {nonce, places, web: true}), []);
  const bad = {
    'no answer': null,
    'another run': {...good, answer: '{"walk":"other"}'},
    'the real server': {...good, answer: '<html>'},
    'another address': {...good, address: '203.0.113.7'},
    'an untrusted certificate': {...good, failure: 'SSLHandshakeException'},
    'a place that was reached': {...good, outside: {...good.outside, 'tcp:1.1.1.1:443': 'reached'}},
    'a name that was found': {...good, outside: {...good.outside, 'name:example.com': 'reached (203.0.113.9)'}},
    'a place that was not tried': {...good, outside: Object.fromEntries(places.slice(1).map(place => [place, 'refused: x']))},
    'a WebView that does not trust the run': {...good, web: {refused: 'ERR_CERT_AUTHORITY_INVALID'}},
    'a WebView that is offline': {...good, web: {...good.web, online: false}},
    'a WebView that got out': {...good, webOutside: {text: 'Example Domain'}},
    'no network': {...good, connected: false},
  };
  for (const [name, said] of Object.entries(bad)) assert.notDeepEqual(probeProblems(said, {nonce, places, web: true}), [], name);
});

test('the real server\'s address is tried last, after every other place', () => {
  assert.deepEqual(outside(['203.0.113.7', '203.0.113.8']).slice(-2), ['tcp:203.0.113.7:443', 'tcp:203.0.113.8:443']);
  assert.ok(outside([]).some(place => place.startsWith('udp:')) && outside([]).some(place => place.includes('::')));
  // WalkProbe stops at the first place it reaches, so the last ones are then never tried.
  assert.match(read('../android/java/io/github/mymayankyadav/lemma/walk/WalkProbe.java'), /if \(result\.startsWith\(REACHED\)\) break;/);
});

test('answers and counters are read from the device\'s own output', () => {
  assert.deepEqual(probeLine('WARNING: linker\nWALK_PROBE {"address":"10.0.2.2"}\n'), {address: '10.0.2.2'});
  assert.equal(probeLine('Aborted'), null);
  assert.deepEqual(instrumentLine('INSTRUMENTATION_RESULT: walk={"a":1}\nINSTRUMENTATION_CODE: -1'), {a: 1});
  assert.equal(instrumentLine('INSTRUMENTATION_RESULT: failure=x\nINSTRUMENTATION_CODE: 0'), null);
  assert.equal(refusedPackets('Chain lemma_walk (1 references)\n pkts bytes target\n 5 300 ACCEPT 0 -- * lo\n 17 900 REJECT 0 -- * * 0.0.0.0/0 0.0.0.0/0'), 17);
  assert.ok(Number.isNaN(refusedPackets('')));
});

test('the name and the trust go into init, netd and every parent of app processes, and nowhere outside the emulator', () => {
  const text = nameAndTrust('0123abcd.0');
  for (const parent of ['1', '$(pidof netd)', '$(pidof zygote64)', '$(pidof webview_zygote)']) assert.ok(text.includes(parent), parent);
  assert.ok(text.includes(`${EMULATOR_HOST} ${CORE_HOST}`) && text.includes('/cacerts/0123abcd.0'));
  assert.match(text, /private_dns_mode off/);
});

test('the runner account that owns the emulator may reach this machine and nothing else', () => {
  const reject = '--reject-with icmp-port-unreachable', listing = ['-P OUTPUT ACCEPT', '-N LEMMA_WALK', '-A OUTPUT -m owner --uid-owner 997 -j LEMMA_WALK',
    `-A LEMMA_WALK -p udp -m udp --dport 53 -j REJECT ${reject}`, `-A LEMMA_WALK -p tcp -m tcp --dport 53 -j REJECT ${reject}`, '-A LEMMA_WALK -o lo -j ACCEPT', `-A LEMMA_WALK -j REJECT ${reject}`].join('\n');
  assert.equal(rulesHold(listing, 997), true);
  for (const other of ['', listing.replace('997', '1000'), listing.replace('-o lo -j', '-j'), listing.replace(/\n[^\n]*$/, ''), `-A OUTPUT -j ACCEPT\n${listing}`]) assert.equal(rulesHold(other, 997), false);
  assert.equal(rulesHold(listing, 998), false);
  assert.deepEqual(rules(997).at(-1).slice(-6), ['-m', 'owner', '--uid-owner', '997', '-j', 'LEMMA_WALK']);
});

test('the proxy swaps the public key and nothing else', () => {
  const keys = {publishable: 'local-key'};
  const next = localHeaders({apikey: 'built-in', authorization: 'Bearer built-in', 'x-other': '1', connection: 'keep-alive'}, keys);
  assert.deepEqual([next.apikey, next.authorization, next['x-other'], next.connection], ['local-key', 'Bearer local-key', '1', undefined]);
  assert.equal(localHeaders({apikey: 'built-in', authorization: 'Bearer person'}, keys).authorization, 'Bearer person');
  assert.equal(localPath('/realtime/v1/websocket?apikey=built-in&vsn=1', keys), '/realtime/v1/websocket?apikey=local-key&vsn=1');
});

test('only the app\'s own Google sign-in is stood in for, and only its own address is handed back', () => {
  assert.equal(signInRequest('/rest/v1/settings'), null);
  assert.match(signInRequest('/auth/v1/authorize?provider=github').error, /provider/);
  assert.match(signInRequest('/auth/v1/authorize?provider=google').error, /PKCE/);
  assert.equal(signInRequest('/auth/v1/authorize?provider=google&code_challenge=c&redirect_to=app').challenge, 'c');
  const link = `https://${CORE_HOST}/auth/v1/verify?token=t&type=magiclink`;
  assert.equal(linkIn({HTML: `<a href="${link.replace('&', '&amp;')}">Sign in</a>`}), link);
  assert.equal(linkIn({Text: 'https://elsewhere.test/auth/v1/verify?token=t'}), null);
  const app = 'io.github.mymayankyadav.lemma.canary://auth/callback?code=1';
  assert.equal(appCallback('/auth/v1/verify', app), app);
  assert.equal(appCallback('/auth/v1/verify', 'https://elsewhere.test/?code=1'), null);
  assert.equal(appCallback('/other', app), null);
});

test('the stand-in phone keeps the native code\'s own rules', () => {
  const token = claims => `x.${Buffer.from(JSON.stringify(claims)).toString('base64url')}.y`;
  const claims = {iss: `https://${CORE_HOST}/auth/v1`, aud: 'authenticated', role: 'authenticated', sub: 'a53a53a5-0000-4000-8000-000000000001', is_anonymous: false, session_id: 's'};
  assert.equal(nativeAccepts(token(claims)), true);
  for (const change of [{iss: 'http://127.0.0.1:54321/auth/v1'}, {is_anonymous: true}, {client_id: 'c'}, {session_id: undefined}]) assert.equal(nativeAccepts(token({...claims, ...change})), false);
  const frame = statementFrame('d\0', claims.sub, claims.sub, claims.sub, Buffer.alloc(32));
  assert.equal(frame.length, 'lemma.a5.local\0'.length + 2 + 4 + 2 + 48 + 1 + 32);
});

test('the stack leaves out what the walk does not use and keeps the app\'s issuer', () => {
  const text = config('17');
  assert.ok(text.includes(`jwt_issuer = "https://${CORE_HOST}/auth/v1"`) && text.includes('major_version = 17'));
  for (const name of OPEN_FUNCTIONS) assert.ok(text.includes(`[functions.${name}]`));
  assert.ok(EXCLUDED.includes('studio'));
  // Each run signs file addresses with a secret of its own.
  assert.notEqual(config('17'), text);
});

test('the check knows which switches Beta testing turns on', () => {
  const all = `const betaDefaults = {...X, driveTasks:true, money: true};\nObject.assign(betaDefaults, {${SWITCHES.filter(name => !['driveTasks', 'money'].includes(name)).map(name => `${name}:true`).join(', ')}});`;
  assert.deepEqual(betaSwitches(all), SWITCHES);
  assert.deepEqual(betaSwitches(all.replace('fileIntake:true', 'fileIntake:false')), SWITCHES.filter(name => name !== 'fileIntake'));
  assert.equal(publicKey('A=1\nVITE_SUPABASE_PUBLISHABLE_KEY=sb_x\n'), 'sb_x');
});

test('the screen list can be walked, and a slip in it is named', () => {
  const list = readList();
  assert.deepEqual(listProblems(list), []);
  const shot = {shot: {id: 'a', name: 'A'}};
  const slip = (screens, message) => assert.match(listProblems({screens}).join('; '), message);
  slip([], /names no screen/);
  slip([{id: 'a', name: 'A', steps: []}], /no step takes a picture/);
  slip([{id: 'a', name: 'A', steps: [{tpa: {name: 'x'}}, shot]}], /one verb/);
  slip([{id: 'a', name: 'A', steps: [{tap: {x: 10, y: 20}}, shot]}], /cannot read/);
  slip([{id: 'a', name: 'A', needs: ['b'], steps: [shot]}, {id: 'b', name: 'B', steps: [{shot: {id: 'b', name: 'B'}}]}], /not an earlier entry/);
  slip([{id: 'a', name: 'A', steps: [shot, shot]}], /taken twice/);
  assert.deepEqual(chosen(list, 'drive-participants').map(screen => screen.id), ['browser', 'drive-new', 'drive-thread', 'drive-participants']);
});

test('controls are found by id first, then by name, and the control itself before its group', () => {
  const nodes = [{box: [0, 0, 1000, 400], 'content-desc': 'Drive tasks'}, {box: [0, 0, 1000, 120], text: 'Drive tasks'}, {box: [0, 0, 0, 0], text: 'Drive tasks'},
    {box: [900, 0, 1000, 100], 'resource-id': 'app:id/browser_menu', text: 'x'}];
  assert.equal(find(nodes, {name: 'drive tasks'}), nodes[1]);
  assert.equal(find(nodes, {id: 'browser_menu', name: 'Drive tasks'}), nodes[3]);
  assert.equal(find(nodes, {name: 'Drive'}), null);
  assert.ok(named('Reading grant form · Open task', '~· open task') && named('Close', 'Done|Close') && !named('', '~x'));
  assert.equal(quote("a'b"), "'a'\\''b'");
});

test('Android\'s enrolment pages: the PIN only into its own field, the sensor only when the page asks', () => {
  const button = {text: 'I agree', clickable: 'true', enabled: 'true'};
  assert.deepEqual(enrolStep([{password: 'true'}, button], false), {pin: true});
  assert.deepEqual(enrolStep([button, {text: 'Touch the sensor'}], false), {press: button});
  assert.deepEqual(enrolStep([{text: 'Touch the sensor'}], false), {touch: true});
  assert.deepEqual(enrolStep([{text: 'Settings'}], false), {});
  assert.deepEqual(enrolStep([{text: 'Touch the sensor'}], true), {});
  assert.equal(fingerprints('{"prints":[{"id":0,"count":1,"accept":0}]}'), 1);
  assert.equal(fingerprints(''), 0);
});

test('page expressions are whole programs, whatever text they look for', () => {
  for (const text of ['Room rent', `a "quote" and 'one'`, '</script>', 'line\nbreak']) {
    for (const expression of [page.show(text), page.click(text), page.select(text, text), page.go(`#/${text}`), page.start('night', 'k')]) assert.doesNotThrow(() => new Function(`return ${expression}`));
  }
  for (const expression of [page.settled, page.complaints, page.signedIn]) assert.doesNotThrow(() => new Function(`return ${expression}`));
});

test('the summary names problems and what was not reached', () => {
  const text = summary([{name: 'Today', mode: 'light', from: 'the emulator\'s screen', problems: ['a | b']}], [{name: 'Thread', mode: 'dark', why: 'x'}], [{name: 'Tablet', why: 'later'}], ['note']);
  for (const part of ['a \\| b', 'Thread (dark): x', 'Tablet: later', '- note']) assert.ok(text.includes(part), part);
});

test('the walk\'s helpers stay in the test APK, and the build takes the files the ordinary walk build takes', () => {
  const apk = read('../apk.sh'), build = read('../../../scripts/build-community-android.sh');
  const list = text => /archive (?:HEAD|"\$android_source") (android app\/browser[\s\S]*?) \| tar/.exec(text)?.[1].split(/[\s\\]+/).filter(Boolean).sort();
  assert.ok(list(build)?.length > 10);
  assert.deepEqual(list(apk), list(build));
  assert.match(apk, /the app contains the walk/);
  const manifest = read('../android/AndroidManifest.xml');
  assert.doesNotMatch(manifest, /<application|exported|<provider|<receiver/);
  // It reports a window's protection and never changes it.
  assert.doesNotMatch(read('../android/java/io/github/mymayankyadav/lemma/walk/WalkDrawingInstrumentation.java'), /clearFlags|setFlags|addFlags|setSecure/);
});
