import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {join} from 'node:path';
import {pathToFileURL} from 'node:url';
import vm from 'node:vm';

const [core, scenario, adapter] = process.argv.slice(2);
const asset = new URL('../../community/assets/public/lemma-native-host-version.js', import.meta.url);
const script = new vm.Script(readFileSync(asset, 'utf8'), {filename: asset.pathname});
const request = {from: 1, to: 2, calendarIds: ['fixture-calendar']};
const result = {permission: 'denied', exactAlarms: false, channelsBlocked: []};
const refusal = Object.assign(new Error('Synthetic calendar refusal'), {code: 'CONTRACT_FIXTURE'});
const nativeCalls = [];
const methods = [
    {name: 'notificationStatus', rtype: 'promise'},
    {name: 'calendarBusy', rtype: 'promise'},
    {name: 'addListener'},
    {name: 'removeListener'},
];
const header = {name: 'LemmaNative', methods};
const other = {name: 'App', methods: []};
const transport = {
    postMessage: () => assert.fail('Fixture may only use its inert dispatch stub'),
};
const runtime = {
    PluginHeaders: [header, other],
    nativePromise(plugin, name, input) {
        nativeCalls.push([plugin, name, input]);
        if (name === 'notificationStatus') return Promise.resolve(result);
        if (name === 'calendarBusy') return Promise.reject(refusal);
        assert.fail('Unexpected fixture dispatch: ' + name);
    },
    nativeCallback(plugin, name, input) {
        nativeCalls.push([plugin, name, input]);
        return 'fixture-listener';
    },
};

if (scenario === 'absent') runtime.PluginHeaders.shift();
if (scenario === 'malformed') header.methods = null;
if (scenario === 'unknown') header.hostVersion = 99;
const before = JSON.stringify(methods);
Object.assign(globalThis, {
    window: globalThis,
    top: scenario === 'frame' ? {} : globalThis,
    location: {origin: scenario === 'foreign' ? 'https://fixture.invalid' : 'https://localhost'},
    androidBridge: scenario === 'no-transport' ? undefined : transport,
    Capacitor: runtime,
});

if (scenario !== 'legacy') script.runInThisContext();
assert.equal(header.hostVersion, scenario === 'versioned' ? 1 : scenario === 'unknown' ? 99 : undefined);
assert.equal(other.hostVersion, undefined);
assert.equal(JSON.stringify(methods), before);
assert.equal(runtime.PluginHeaders.length, scenario === 'absent' ? 1 : 2);
assert.deepEqual(nativeCalls, []);
if (scenario === 'versioned') {
    assert.deepEqual(Object.getOwnPropertyDescriptor(header, 'hostVersion'), {
        value: 1, enumerable: true, writable: false, configurable: false,
    });
    script.runInThisContext();
    assert.equal(header.hostVersion, 1);
}

if (!['legacy', 'versioned', 'unknown', 'absent', 'malformed'].includes(scenario)) process.exit(0);
const requireFromCore = createRequire(join(core, 'package.json'));
await import(pathToFileURL(requireFromCore.resolve('@capacitor/core')).href);

let bound;
if (adapter === 'port') {
    const {platformPort} = await import(pathToFileURL(join(core, 'src/platform/port.ts')).href);
    const discovery = platformPort.discover();
    const registered = scenario !== 'absent' && scenario !== 'malformed';
    assert.equal(discovery.kind, registered ? 'legacy-android' : 'unsupported');
    bound = await platformPort.native();
} else {
    assert.equal(adapter, 'legacy');
    const {lemmaNative} = await import(pathToFileURL(join(core, 'src/platform/bridge.ts')).href);
    bound = await lemmaNative();
}
if (scenario === 'absent' || scenario === 'malformed') {
    // The old Capacitor proxy itself throws for a null method list; the port refuses it explicitly.
    const failure = scenario === 'malformed' && adapter === 'legacy'
        ? TypeError : {code: 'UNIMPLEMENTED'};
    await assert.rejects(bound.notificationStatus(), failure);
    assert.deepEqual(nativeCalls, []);
} else {
    assert.equal(await bound.notificationStatus(), result);
    await assert.rejects(bound.calendarBusy(request), error => error === refusal);
    const listener = await bound.addListener('timerAction', () => assert.fail('Unexpected listener delivery'));
    await listener.remove();
    assert.deepEqual(nativeCalls, [
        ['LemmaNative', 'notificationStatus', undefined],
        ['LemmaNative', 'calendarBusy', request],
        ['LemmaNative', 'addListener', {eventName: 'timerAction'}],
        ['LemmaNative', 'removeListener', {eventName: 'timerAction', callbackId: 'fixture-listener'}],
    ]);
}
