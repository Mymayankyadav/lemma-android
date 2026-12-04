import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {JSDOM} from 'jsdom';

const asset = name => readFileSync(new URL(`../../community/assets/public/${name}`, import.meta.url), 'utf8');
const hostVersion = asset('lemma-native-host-version.js');
const compatibility = asset('lemma-bridge-compatibility.js');

function startup(t, {url = 'https://localhost/lemma/#/', host, required = 2, transport = true} = {}) {
    const dom = new JSDOM('<main id="main-content"><h1>Today</h1></main>', {
        url, runScripts: 'outside-only',
        beforeParse(window) {
            assert.equal(window.document.head, null);
            window.Capacitor = {PluginHeaders: [{name: 'LemmaNative', methods: [{name: 'notificationStatus'}]}]};
            if (host) window.Capacitor.PluginHeaders[0].hostVersion = host;
            if (transport) window.androidBridge = {postMessage: () => assert.fail('Compatibility must not dispatch native calls')};
            window.eval(hostVersion);
            Object.defineProperty(window, 'LemmaRequiredBridgeVersion', {value: required});
            window.eval(compatibility);
        },
    });
    t.after(() => dom.window.close());
    return dom.window;
}

const waitForMutations = () => new Promise(resolve => setImmediate(resolve));

test('bridge mismatch hides the test feature and Settings prompts for an update', async t => {
    const window = startup(t);
    const {document, LemmaBridgeCompatibility: check} = window;
    assert.equal(check.bridgeVersion, 1);
    assert.equal(check.needsUpdate, true);
    assert.equal(check.supports(1), true);
    assert.equal(check.supports(2), false);

    document.querySelector('main').insertAdjacentHTML('beforeend', `
        <button id="test-feature" data-lemma-min-bridge="2">Test feature</button>
        <button id="existing-feature" data-lemma-min-bridge="1">Existing feature</button>
    `);
    await waitForMutations();
    assert.equal(window.getComputedStyle(document.querySelector('#test-feature')).display, 'none');
    assert.notEqual(window.getComputedStyle(document.querySelector('#existing-feature')).display, 'none');
    assert.equal(document.querySelector('[role="status"]'), null);

    window.history.pushState(null, '', '#/settings?section=advanced');
    document.querySelector('main').outerHTML = '<main id="main-content"><h1>Settings</h1></main>';
    await waitForMutations();
    assert.equal(document.querySelector('main [role="status"]').textContent, 'Update the app');
    window.history.pushState(null, '', '#/Settings/?section=advanced');
    document.querySelector('main').outerHTML = '<main id="main-content"><h1>Settings</h1></main>';
    await waitForMutations();
    assert.equal(document.querySelectorAll('main [role="status"]').length, 1);
    window.history.pushState(null, '', '#/');
    window.dispatchEvent(new window.PopStateEvent('popstate'));
    assert.equal(document.querySelector('[role="status"]'), null);
});

test('a compatible host keeps eligible features visible and Settings clear', async t => {
    const window = startup(t, {url: 'https://localhost/lemma/#/settings', host: 2});
    const {document} = window;
    document.querySelector('main').insertAdjacentHTML('beforeend',
        '<button id="test-feature" data-lemma-min-bridge="2">Test feature</button>');
    await waitForMutations();
    assert.equal(window.LemmaBridgeCompatibility.needsUpdate, false);
    assert.notEqual(window.getComputedStyle(document.querySelector('#test-feature')).display, 'none');
    assert.equal(document.querySelector('[role="status"]'), null);
});

test('browser and foreign pages receive no Android compatibility hook', t => {
    const browser = startup(t, {transport: false});
    const foreign = startup(t, {url: 'https://example.invalid/lemma/#/settings'});
    assert.equal(browser.LemmaBridgeCompatibility, undefined);
    assert.equal(foreign.LemmaBridgeCompatibility, undefined);
});
