import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { LIFE_BRIDGE_VERSION, LIFE_CAPABILITIES, LIFE_PLUGIN_NAME } from '../../bridge/web/contract.ts';
import { extendPlatformPort } from '../../bridge/web/port.ts';

const fixtures = JSON.parse(readFileSync(new URL(
  '../../android/app/src/test/resources/a7-browser-open.json', import.meta.url,
), 'utf8'));

for (const fixture of fixtures) {
  test(fixture.name, async () => {
    const enabled = Boolean(fixture.lifeEnabled || fixture.browserEnabled);
    const capabilities = Object.fromEntries(LIFE_CAPABILITIES.map(name => [
      name, { available: name === 'browser' && fixture.browserEnabled, permission: 'not-needed' },
    ]));
    const calls = [];
    const workspace = {
      location: { origin: 'https://localhost', pathname: '/lemma/' },
      androidBridge: { postMessage() {} },
      Capacitor: {
        isNativePlatform: () => true,
        getPlatform: () => 'android',
        PluginHeaders: [{
          name: LIFE_PLUGIN_NAME,
          methods: ['lifeCapabilities', 'browserOpen'].map(name => ({ name, rtype: 'promise' })),
        }],
        async nativePromise(plugin, method, request) {
          assert.equal(plugin, LIFE_PLUGIN_NAME);
          calls.push({ method, request });
          return method === 'lifeCapabilities'
            ? { ok: true, bridgeVersion: LIFE_BRIDGE_VERSION, enabled, capabilities }
            : fixture.result;
        },
      },
    };
    workspace.top = workspace;
    const corePort = {
      version: 1,
      discover: () => ({ kind: 'legacy-android', methods: [] }),
      native: async () => ({}),
    };

    Object.defineProperty(globalThis, 'window', { configurable: true, value: workspace });
    try {
      const { life } = extendPlatformPort(corePort, { enabled: () => true, ownerSession: () => 'fixture-owner' });
      assert.deepEqual(await life.browserOpen(fixture.request), fixture.result);
      if (fixture.webRejects) {
        assert.deepEqual(calls, []);
      } else {
        const expected = [{ method: 'lifeCapabilities', request: { bridgeVersion: LIFE_BRIDGE_VERSION } }];
        if (enabled) expected.push({ method: 'browserOpen', request: fixture.request });
        assert.deepEqual(calls, expected);
      }
    } finally {
      Reflect.deleteProperty(globalThis, 'window');
    }
  });
}
