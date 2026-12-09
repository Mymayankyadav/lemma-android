import assert from 'node:assert/strict';
import {join, resolve} from 'node:path';
import {pathToFileURL} from 'node:url';

// Pass a Core checkout with its installed dependencies to exercise the real consuming adapter.
assert.ok(process.argv[2], 'Usage: node --import tsx bridge/test/core-security-fixture.mjs <Core checkout>');
const core = resolve(process.argv[2]);
import {LIFE_METHODS} from '../web/requests.ts';
import {LIFE_BRIDGE_VERSION} from '../web/contract.ts';

const calls = [];
const legacy = {name: 'LemmaNative', methods: [{name: 'keyTap', rtype: 'promise'}]};
const life = {name: 'LemmaLife', methods: LIFE_METHODS.map(name => ({name, rtype: 'promise'}))};
const runtime = {
  PluginHeaders: [legacy, life],
  nativePromise(plugin, method, data) {
    calls.push([plugin, method, data]);
    if (method === 'setSecureWindow') return Promise.resolve({ok: true});
    if (method === 'confirmAppLock') return Promise.resolve({authenticated: true});
    assert.fail('Unexpected dispatch: ' + method);
  },
  nativeCallback() { assert.fail('Unexpected callback transport'); },
};
Object.assign(globalThis, {
  window: globalThis,
  top: globalThis,
  location: {origin: 'https://localhost', pathname: '/lemma/'},
  androidBridge: {postMessage() { assert.fail('Unexpected raw transport'); }},
  Capacitor: runtime,
});
await import('@capacitor/core');
const {platformPort} = await import(pathToFileURL(join(core, 'src/platform/port.ts')).href);
assert.equal(LIFE_BRIDGE_VERSION, 5);
assert.equal(LIFE_METHODS.length, 39);
assert.equal(platformPort.discover().kind, 'legacy-android');
assert.ok(platformPort.discover().methods.includes('setSecureWindow'));
assert.ok(platformPort.discover().methods.includes('confirmAppLock'));
const native = await platformPort.native();
assert.deepEqual(await native.setSecureWindow({enabled: true}), {ok: true});
assert.deepEqual(await native.confirmAppLock(), {authenticated: true});
assert.deepEqual(calls, [
  ['LemmaLife', 'setSecureWindow', {enabled: true}],
  ['LemmaLife', 'confirmAppLock', {}],
]);
runtime.PluginHeaders = [legacy];
assert.ok(!platformPort.discover().methods.includes('setSecureWindow'));
assert.ok(!platformPort.discover().methods.includes('confirmAppLock'));
await assert.rejects(native.confirmAppLock(), {code: 'UNIMPLEMENTED'});
console.log('PASS: actual Core adapter discovers and dispatches both methods through the shared LemmaLife headers; removing the installed header reproduces the original failure.');
