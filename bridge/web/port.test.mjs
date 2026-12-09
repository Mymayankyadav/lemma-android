import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInNewContext} from 'node:vm';
import {
  BROWSER_PEEK_CONTEXT_READY_EVENT,
  BROWSER_PEEK_LAYOUT_PROPERTY,
  BROWSER_PEEK_LAYOUTS,
  BROWSER_PEEK_METHODS,
  BROWSER_PEEK_MODES,
  BROWSER_PEEK_SIZES,
  BROWSER_PEEK_SOURCES,
  BROWSER_PEEK_STATE_EVENT,
  BROWSER_SEARCH_MAX_LIMIT,
  BROWSER_SEARCH_MAX_QUERY_LENGTH,
  LIFE_BRIDGE_VERSION,
  LIFE_CAPABILITIES,
  LIFE_PLUGIN_NAME,
} from './contract.ts';
import {extendPlatformPort} from './port.ts';
import {LIFE_METHODS} from './requests.ts';

const {cases: lifeCases, miniBrowser} = JSON.parse(readFileSync(new URL('../contract/fixtures.json', import.meta.url), 'utf8'));
const a23Fixtures = JSON.parse(readFileSync(new URL('../contract/a23-search.json', import.meta.url), 'utf8'));
const fixtures = [...lifeCases, ...a23Fixtures.cases, ...miniBrowser.cases];
const unsupported = {ok: false, error: 'unsupported'};
const invalidRequest = {ok: false, error: 'invalid_request'};
const unavailable = {ok: false, error: 'unavailable'};
const nativeOptions = {enabled: () => true, ownerSession: () => 'fixture-session'};
const securityMethods = [
  {method: 'setSecureWindow', request: {enabled: true}, field: 'ok'},
  {method: 'confirmAppLock', request: undefined, field: 'authenticated'},
];
const policyRevision = 'a'.repeat(64);
const defaultsRevision = 'b'.repeat(64);
const signatureBase64 = 'MAYCAQECAQE=';

function policyEdit(targetKind, target, scope, decision) {
  const statement = [
    'org.lemma.browser.rules/policy-edit/v1', 'fixture-key', 'fixture-owner', 'fixture-phone',
    policyRevision, defaultsRevision, targetKind, target, 'read', scope, 'blocked', decision,
    '1800000000', '1800000300', '',
  ].join('\n');
  return {statement, signatureBase64};
}

const sessionException = {
  statement: [
    'org.lemma.browser.rules/class-relaxation/v1', 'fixture-key', 'fixture-owner', 'fixture-phone',
    'fixture-browser', 'c'.repeat(64), defaultsRevision, 'https://fixture.invalid', 'read', 'standard',
    'session-only', 'allow', '1800000000', '1800000300', '',
  ].join('\n'),
  signatureBase64,
};

function capabilityResponse(overrides = {}, miniBrowserAvailable = false) {
  return {
    ok: true,
    bridgeVersion: LIFE_BRIDGE_VERSION,
    enabled: true,
    capabilities: Object.fromEntries(LIFE_CAPABILITIES.map(name =>
      [name, {available: name === 'miniBrowser' && miniBrowserAvailable, permission: 'not-needed'}],
    )),
    ...overrides,
  };
}

function createHost(reply = method => method === 'lifeCapabilities' ? capabilityResponse() : unsupported) {
  const calls = [];
  const methods = LIFE_METHODS.map(name => ({name, rtype: 'promise'}));
  const host = {
    location: {origin: 'https://localhost', pathname: '/lemma/settings'},
    androidBridge: {postMessage() {}, addEventListener() {}, removeEventListener() {}},
    Capacitor: {
      isNativePlatform: () => true,
      getPlatform: () => 'android',
      PluginHeaders: [{name: LIFE_PLUGIN_NAME, methods}],
      async nativePromise(plugin, method, request) {
        assert.equal(this, host.Capacitor);
        assert.equal(plugin, LIFE_PLUGIN_NAME);
        calls.push({method, request});
        return reply(method, request);
      },
    },
  };
  host.top = host;
  return {host, calls, methods};
}

async function withWindow(host, run) {
  const original = Object.getOwnPropertyDescriptor(globalThis, 'window');
  Object.defineProperty(globalThis, 'window', {configurable: true, value: host});
  try {
    return await run();
  } finally {
    if (original) Object.defineProperty(globalThis, 'window', original);
    else Reflect.deleteProperty(globalThis, 'window');
  }
}

function createCore() {
  return {
    version: 1,
    capabilities: {kind: 'legacy-android', methods: ['timerClear']},
    plugin: {timerClear: async () => 'legacy'},
    discover() { return this.capabilities; },
    async native() { return this.plugin; },
  };
}

test('the web facade forwards all 39 declared methods and consumes the shared wire fixtures', async t => {
  assert.equal(LIFE_METHODS.length, 39);
  assert.equal(a23Fixtures.bridgeVersion, miniBrowser.capabilityRequests.compatibleVersion);
  assert.equal(a23Fixtures.plugin, LIFE_PLUGIN_NAME);
  assert.equal(a23Fixtures.methods.browserSearchLocal.maxLimit, BROWSER_SEARCH_MAX_LIMIT);
  assert.equal(a23Fixtures.methods.browserSearchLocal.maxQueryLength, BROWSER_SEARCH_MAX_QUERY_LENGTH);
  assert.equal(a23Fixtures.methods.browserSuggest.maxQueryLength, BROWSER_SEARCH_MAX_QUERY_LENGTH);
  assert.deepEqual(new Set(fixtures.map(fixture => fixture.method)), new Set(LIFE_METHODS));
  for (const fixture of fixtures) {
    await t.test(fixture.name, async () => {
      const request = fixture.request ?? {};
      const miniBrowserAvailable = BROWSER_PEEK_METHODS.includes(fixture.method) && fixture.scenario !== 'mini_browser_disabled';
      const {host, calls} = createHost(method => {
        if (method === 'lifeCapabilities' && fixture.method !== method) {
          return capabilityResponse({enabled: fixture.scenario !== 'disabled'}, miniBrowserAvailable);
        }
        return fixture.method === 'lifeCapabilities' && fixture.result.ok
          ? {...fixture.result, bridgeVersion: LIFE_BRIDGE_VERSION} : fixture.result;
      });
      await withWindow(host, async () => {
        const port = extendPlatformPort(createCore(), nativeOptions);
        const result = await port.life[fixture.method](request);
        const expectedResult = fixture.method === 'lifeCapabilities' && fixture.result.ok
          ? {...fixture.result, bridgeVersion: LIFE_BRIDGE_VERSION} : fixture.result;
        assert.deepEqual(result, expectedResult);
        // The web edge rejects malformed JSON before a phone call. The native suite
        // exercises the same malformed cases against the platform boundary directly.
        if (fixture.scenario === 'invalid_security_request') {
          assert.deepEqual(calls, []);
          return;
        }
        if (result.ok === false && result.error === 'invalid_request' && calls.length === 0) return;
        const expected = [{method: 'lifeCapabilities', request: {bridgeVersion: LIFE_BRIDGE_VERSION}}];
        if (fixture.method !== 'lifeCapabilities' && !['disabled', 'mini_browser_disabled'].includes(fixture.scenario)) {
          expected.push({method: fixture.method, request});
        }
        assert.deepEqual(calls, expected);
      });
    });
  }
});

test('the extension preserves Core version, discovery and receiver-bound methods', async () => {
  const core = createCore();
  const port = extendPlatformPort(core);
  assert.equal(port.version, 1);
  assert.equal(port.discover(), core.capabilities);
  assert.equal(await port.native(), core.plugin);
  assert.equal(await (await port.native()).timerClear(), 'legacy');
  assert.deepEqual(Object.keys(port.life), [...LIFE_METHODS, 'supports']);
});

test('Life is off by default and the web, iPad, foreign origin and subframes stay unbound', async () => {
  const core = createCore();
  const {host, calls} = createHost();
  await withWindow(host, async () => {
    assert.deepEqual(await extendPlatformPort(core).life.lifeCapabilities(), unsupported);
    assert.deepEqual(await extendPlatformPort(core, {enabled: () => true}).life.rulesGet(), unsupported);
    const {life} = extendPlatformPort(core, nativeOptions);
    host.Capacitor.getPlatform = () => 'ios';
    assert.deepEqual(await life.rulesGet(), unsupported);
    host.Capacitor.getPlatform = () => 'android';
    host.location.origin = 'https://foreign.example';
    assert.deepEqual(await life.rulesGet(), unsupported);
    host.location.origin = 'https://localhost';
    host.location.pathname = '/lemma-unrelated/settings';
    assert.deepEqual(await life.rulesGet(), unsupported);
    host.location.pathname = '/lemma/settings';
    host.top = {};
    assert.deepEqual(await life.rulesGet(), unsupported);
    host.top = host;
    core.capabilities = {kind: 'unsupported', methods: []};
    assert.deepEqual(await life.rulesGet(), unsupported);
  });
  assert.deepEqual(await extendPlatformPort(core, nativeOptions).life.rulesGet(), unsupported);
  assert.deepEqual(calls, []);
});

test('the adapter requires one registered promise header for the plugin and the method', async () => {
  const {host, calls, methods} = createHost();
  const {life} = extendPlatformPort(createCore(), nativeOptions);
  await withWindow(host, async () => {
    const original = host.Capacitor.PluginHeaders[0];
    host.Capacitor.PluginHeaders.push(original);
    assert.deepEqual(await life.rulesGet(), unsupported);
    assert.deepEqual(calls, []);
    host.Capacitor.PluginHeaders.pop();
    const method = methods.find(entry => entry.name === 'rulesGet');
    method.rtype = 'callback';
    assert.deepEqual(await life.rulesGet(), unsupported);
    method.rtype = 'promise';
    methods.push(method);
    assert.deepEqual(await life.rulesGet(), unsupported);
    assert.deepEqual(calls.map(call => call.method), ['lifeCapabilities', 'lifeCapabilities']);
  });
});

test('only the exact enabled v5 handshake dispatches a Life operation', async () => {
  for (const value of [1, 2, 3, 4, 6, '5', null]) {
    const {host, calls} = createHost(() => capabilityResponse({bridgeVersion: value}));
    await withWindow(host, async () => {
      const {life} = extendPlatformPort(createCore(), nativeOptions);
      assert.deepEqual(await life.rulesGet(), unsupported);
      assert.deepEqual(calls.map(call => call.method), ['lifeCapabilities']);
    });
  }
  for (const reply of [capabilityResponse({enabled: false}), capabilityResponse({capabilities: {}})]) {
    const {host, calls} = createHost(() => reply);
    await withWindow(host, async () => {
      const {life} = extendPlatformPort(createCore(), nativeOptions);
      assert.deepEqual(await life.rulesGet(), unsupported);
      assert.deepEqual(calls.map(call => call.method), ['lifeCapabilities']);
    });
  }
});

test('mini-browser discovery requires the Canary capability, framed transport and registered promise', async () => {
  const request = {url: 'https://example.invalid/reference', mode: 'dock', from: 'tutor'};
  const opened = {ok: true, shown: true, tabId: 'tab-fixture'};
  for (const available of [false, true]) {
    const {host, calls, methods} = createHost(method => method === 'lifeCapabilities'
      ? capabilityResponse({}, available) : opened);
    await withWindow(host, async () => {
      const {life} = extendPlatformPort(createCore(), nativeOptions);
      assert.equal(await life.supports('browserPeek'), available);
      assert.deepEqual(await life.browserPeek(request), available ? opened : unsupported);
      assert.deepEqual(calls.map(call => call.method), available
        ? ['lifeCapabilities', 'lifeCapabilities', 'browserPeek'] : ['lifeCapabilities', 'lifeCapabilities']);
      methods.splice(methods.findIndex(entry => entry.name === 'browserPeek'), 1);
      assert.equal(await life.supports('browserPeek'), false);
      assert.deepEqual(await life.browserPeek(request), unsupported);
      methods.push({name: 'browserPeek', rtype: 'promise'});
      delete host.androidBridge.addEventListener;
      assert.equal(await life.supports('browserPeek'), false);
      assert.deepEqual(await life.browserPeekContext(), unsupported);
    });
    assert.equal(calls.filter(call => call.method === 'browserPeek').length, Number(available));
    assert.equal(calls.some(call => call.method === 'browserPeekContext'), false);
  }
});

test('context failures expose only the refusal and replies cannot outlive the workspace owner or origin', async () => {
  const page = {title: 'A quoted title', url: 'https://example.invalid/reference', selection: 'Reference excerpt'};
  const refused = {ok: false, error: 'consent_required'};
  for (const [response, expected] of [
    [{...refused, ...page}, refused],
    [{ok: true, ...page, rawPage: 'extra data'}, unavailable],
    [{ok: true, ...page, selection: null}, unavailable],
    [{ok: true, ...page, url: 'file:///independent-fixture.html'}, unavailable],
  ]) {
    const {host} = createHost(method => method === 'lifeCapabilities' ? capabilityResponse({}, true) : response);
    await withWindow(host, async () => {
      const {life} = extendPlatformPort(createCore(), nativeOptions);
      assert.deepEqual(await life.browserPeekContext(), expected);
    });
  }

  let ownerSession = 'fixture-first-owner';
  const {host} = createHost(method => {
    if (method === 'lifeCapabilities') return capabilityResponse({}, true);
    ownerSession = 'fixture-other-owner';
    return {ok: true, ...page};
  });
  await withWindow(host, async () => {
    const {life} = extendPlatformPort(createCore(), {...nativeOptions, ownerSession: () => ownerSession});
    assert.deepEqual(await life.browserPeekContext(), {ok: false, error: 'state_changed'});
    const send = host.Capacitor.nativePromise;
    host.Capacitor.nativePromise = async function (plugin, method, request) {
      const result = await send.call(this, plugin, method, request);
      if (method === 'browserPeekContext') host.location.origin = 'https://foreign.example';
      return result;
    };
    assert.deepEqual(await life.browserPeekContext(), unsupported);
  });
});

test('native event script emits fixture details, applies dock CSS before dispatch, and refuses foreign frames', () => {
  assert.equal(miniBrowser.bridgeVersion, LIFE_BRIDGE_VERSION);
  assert.deepEqual(miniBrowser.capabilityRequests, {
    current: {bridgeVersion: LIFE_BRIDGE_VERSION}, compatible: {}, compatibleVersion: 4,
  });
  assert.deepEqual(miniBrowser.modes, BROWSER_PEEK_MODES);
  assert.deepEqual(miniBrowser.sources, BROWSER_PEEK_SOURCES);
  assert.deepEqual(miniBrowser.sizes, BROWSER_PEEK_SIZES);
  const states = miniBrowser.events[BROWSER_PEEK_STATE_EVENT];
  const consent = miniBrowser.events[BROWSER_PEEK_CONTEXT_READY_EVENT];
  assert.equal(states.css.property, BROWSER_PEEK_LAYOUT_PROPERTY);
  assert.deepEqual(states.css.values, BROWSER_PEEK_LAYOUTS);

  const nativeSource = readFileSync(new URL('../../android/app/src/main/java/io/github/mymayankyadav/lemma/bridge/MiniBrowserContract.java',
    import.meta.url), 'utf8');
  const template = /WORKSPACE_EVENT = """\s*([\s\S]*?)\s*""";/u.exec(nativeSource)?.[1];
  assert.ok(template, 'the Java WebView event script is present');

  const window = new EventTarget();
  window.top = window;
  window.location = {origin: 'https://localhost', pathname: '/lemma/tutor/fixture'};
  window.androidBridge = {addEventListener() {}, removeEventListener() {}};
  const events = [];
  const cssWrites = [];
  const document = {documentElement: {style: {setProperty(name, value) { cssWrites.push({name, value}); }}}};
  for (const name of [BROWSER_PEEK_STATE_EVENT, BROWSER_PEEK_CONTEXT_READY_EVENT]) {
    window.addEventListener(name, event => {
      events.push({name, detail: structuredClone(event.detail), layout: cssWrites.at(-1)?.value});
    });
  }
  const execute = (name, detail, layout) => runInNewContext(
    template.replace('%s', () => JSON.stringify({name, detail, layout})), {window, document, CustomEvent},
  );

  for (const [index, fixture] of states.cases.entries()) {
    assert.equal(execute(BROWSER_PEEK_STATE_EVENT, fixture.detail, fixture.layout), true);
    assert.deepEqual(events[index], {name: BROWSER_PEEK_STATE_EVENT, detail: fixture.detail, layout: fixture.layout});
    assert.deepEqual(cssWrites[index], {name: BROWSER_PEEK_LAYOUT_PROPERTY, value: fixture.layout});
    window.location.pathname = '/lemma/reader/fixture';
  }
  for (const fixture of consent.cases) {
    assert.equal(execute(BROWSER_PEEK_CONTEXT_READY_EVENT, fixture.detail, null), true);
    assert.deepEqual(events.at(-1), {name: BROWSER_PEEK_CONTEXT_READY_EVENT, detail: fixture.detail, layout: 'none'});
  }
  assert.equal(cssWrites.length, states.cases.length);

  for (const [origin, pathname, top, channel] of [
    ['https://foreign.example', '/lemma/', window, window.androidBridge],
    ['https://localhost', '/outside/', window, window.androidBridge],
    ['https://localhost', '/lemma/%2e%2e/outside/', window, window.androidBridge],
    ['https://localhost', '/lemma/', new EventTarget(), window.androidBridge],
    ['https://localhost', '/lemma/', window, {postMessage() {}}],
  ]) {
    window.location = {origin, pathname};
    window.top = top;
    window.androidBridge = channel;
    assert.equal(execute(BROWSER_PEEK_STATE_EVENT, states.cases[0].detail, 'dock-bottom'), false);
    assert.equal(execute(BROWSER_PEEK_CONTEXT_READY_EVENT, consent.cases[0].detail, null), false);
  }
  assert.equal(events.length, states.cases.length + consent.cases.length);
  assert.equal(cssWrites.length, states.cases.length);
});

test('browser search methods reject invalid request shapes before any phone call', async () => {
  const {host, calls} = createHost();
  await withWindow(host, async () => {
    const {life} = extendPlatformPort(createCore(), nativeOptions);
    for (const limit of [0, 0.5, BROWSER_SEARCH_MAX_LIMIT + 1, '5', null]) {
      assert.deepEqual(await life.browserSearchLocal({q: 'garden', limit}), invalidRequest);
    }
    const q = 'x'.repeat(BROWSER_SEARCH_MAX_QUERY_LENGTH + 1);
    assert.deepEqual(await life.browserSearchLocal({q, limit: 5}), invalidRequest);
    assert.deepEqual(await life.browserSuggest({q}), invalidRequest);
    assert.deepEqual(await life.browserSettingsOpen({section: 'browser'}), invalidRequest);
    assert.deepEqual(await life.browserOpenTab({background: false}), invalidRequest);
    assert.deepEqual(calls, []);
  });
});

test('browser search requires its advertised promises and validates native results', async () => {
  const privateRow = {kind: 'private', url: 'https://example.invalid', title: 'Private'};
  const row = {kind: 'tab', url: 'https://example.invalid', title: 'Tab'};
  const requests = [
    ['browserSearchLocal', {q: 'garden', limit: 1}, {ok: true, results: [privateRow]}],
    ['browserSearchLocal', {q: 'garden', limit: 1}, {ok: true, results: [row, row]}],
    ['browserSearchLocal', {q: 'garden', limit: 1}, {ok: true, results: [{...row, title: null}]}],
    ['browserSuggest', {q: 'garden'}, {ok: true, suggestions: [1]}],
  ];
  for (const [method, request, malformed] of requests) {
    const {host, calls, methods} = createHost(name => name === 'lifeCapabilities' ? capabilityResponse() : malformed);
    await withWindow(host, async () => {
      const {life} = extendPlatformPort(createCore(), nativeOptions);
      assert.deepEqual(await life[method](request), unavailable);
      methods.find(entry => entry.name === method).rtype = 'callback';
      assert.deepEqual(await life[method](request), unsupported);
    });
    assert.deepEqual(calls.map(call => call.method), ['lifeCapabilities', method, 'lifeCapabilities']);
  }
});

test('both security methods require their own promise headers in Life discovery', async () => {
  const {host, calls, methods} = createHost();
  const {life} = extendPlatformPort(createCore(), nativeOptions);
  await withWindow(host, async () => {
    for (const {method, request, field} of securityMethods) {
      const entry = methods.find(entry => entry.name === method);
      assert.equal(entry.rtype, 'promise');
      entry.rtype = 'callback';
      assert.deepEqual(await life[method](request), {[field]: false});
      entry.rtype = 'promise';
    }
  });
  assert.deepEqual(calls.map(call => call.method), ['lifeCapabilities', 'lifeCapabilities']);
});

test('security methods accept only one own boolean field in the reply', async () => {
  for (const {method, request, field} of securityMethods) {
    const success = {[field]: true};
    const failure = {[field]: false};
    let readAccessor = false;
    const accessor = {get [field]() { readAccessor = true; return true; }};
    const badResponses = [
      true, null, {}, [success], {...success, extra: true}, {[field]: 'true'},
      {...success, [Symbol('extra')]: true}, Object.create(success), accessor,
    ];
    for (const [response, expected] of [[success, success], [failure, failure], ...badResponses.map(value => [value, failure])]) {
      const {host, calls} = createHost(name => name === 'lifeCapabilities' ? capabilityResponse() : response);
      await withWindow(host, async () => {
        const {life} = extendPlatformPort(createCore(), nativeOptions);
        assert.deepEqual(await life[method](request), expected);
      });
      assert.deepEqual(calls.at(-1), {method, request: request ?? {}});
    }
    assert.equal(readAccessor, false);
  }
});

test('security methods resolve false when discovery or native dispatch fails', async () => {
  const hostileCapabilities = {get browser() { throw new Error('fixture capability unavailable'); }};
  for (const {method, request, field} of securityMethods) {
    const failureScenarios = [
      {reply: () => Promise.reject(new Error('fixture handshake unavailable')), calls: ['lifeCapabilities']},
      {reply: () => capabilityResponse({capabilities: hostileCapabilities}), calls: ['lifeCapabilities']},
      {
        reply: name => name === 'lifeCapabilities'
          ? capabilityResponse()
          : Promise.reject(new Error('fixture transport unavailable')),
        calls: ['lifeCapabilities', method],
      },
    ];
    for (const scenario of failureScenarios) {
      const {host, calls} = createHost(scenario.reply);
      await withWindow(host, async () => {
        const {life} = extendPlatformPort(createCore(), nativeOptions);
        assert.deepEqual(await life[method](request), {[field]: false});
      });
      assert.deepEqual(calls.map(call => call.method), scenario.calls);
    }
  }
});

test('security successes are retired if the workspace owner changes during dispatch', async () => {
  for (const {method, request, field} of securityMethods) {
    let ownerSession = 'fixture-old-session';
    const {host, calls} = createHost(name => {
      if (name === 'lifeCapabilities') return capabilityResponse();
      ownerSession = 'fixture-new-session';
      return {[field]: true};
    });
    await withWindow(host, async () => {
      const {life} = extendPlatformPort(createCore(), {...nativeOptions, ownerSession: () => ownerSession});
      assert.deepEqual(await life[method](request), {[field]: false});
    });
    assert.deepEqual(calls.map(call => call.method), ['lifeCapabilities', method]);
  }
});

test('unexpected and sensitive request fields never reach the transport', async () => {
  const {host, calls} = createHost();
  await withWindow(host, async () => {
    const {life} = extendPlatformPort(createCore(), nativeOptions);
    assert.deepEqual(await life.mailImapConnect({
      host: 'imap.fixture.example', port: 993, user: 'fixture', password: 'discard',
    }), invalidRequest);
    assert.deepEqual(await life.browserDrive({preset: 'research', code: 'discard'}), invalidRequest);
    assert.deepEqual(await life.rulesSet({
      changes: [{target: 'https://fixture.example', actionClass: 'read', decision: 'allow', scope: 'session', signature: 'discard'}],
    }), invalidRequest);
    assert.deepEqual(await life.rulesSet({
      changes: [{
        target: 'fixture.invalid', actionClass: 'read', decision: 'allow', scope: 'session',
        policyEdit: policyEdit('site', 'https://fixture.invalid', 'session', 'allow'),
      }],
    }), invalidRequest);
    assert.deepEqual(await life.rulesSet({
      changes: [{target: 'fixture.invalid', actionClass: 'read', decision: 'allow', scope: 'session', sessionException}],
    }), invalidRequest);
    assert.deepEqual(calls, []);
  });
});

test('rulesSet returns each applied change with its exact proofs or unsigned tightening', async () => {
  const tighten = {target: 'fixture.invalid', actionClass: 'read', decision: 'blocked', scope: 'all'};
  const group = {target: 'commerce', actionClass: 'read', decision: 'session-only', scope: 'all'};
  const session = {target: 'fixture.invalid', actionClass: 'read', decision: 'allow', scope: 'session'};
  const unchanged = {target: 'other.invalid', actionClass: 'read', decision: 'blocked', scope: 'all'};
  const request = {changes: [tighten, unchanged, group, session]};
  const response = {
    ok: true, applied: 3, changes: [
      tighten,
      {...group, policyEdit: policyEdit('group', 'commerce', 'permanent', 'session-only')},
      {...session, policyEdit: policyEdit('site', 'https://fixture.invalid', 'session', 'allow'), sessionException},
    ],
  };
  const {host, calls} = createHost(method => method === 'lifeCapabilities' ? capabilityResponse() : response);
  await withWindow(host, async () => {
    const {life} = extendPlatformPort(createCore(), nativeOptions);
    assert.deepEqual(await life.rulesSet(request), response);
    assert.deepEqual(calls.at(-1), {method: 'rulesSet', request});
  });
});

test('rulesSet accepts an empty applied list when all requested changes are unchanged', async () => {
  const request = {changes: [{target: 'fixture.invalid', actionClass: 'read', decision: 'blocked', scope: 'all'}]};
  const response = {ok: true, applied: 0, changes: []};
  const {host, calls} = createHost(method => method === 'lifeCapabilities' ? capabilityResponse() : response);
  await withWindow(host, async () => {
    const {life} = extendPlatformPort(createCore(), nativeOptions);
    assert.deepEqual(await life.rulesSet(request), response);
    assert.deepEqual(calls.at(-1), {method: 'rulesSet', request});
  });
});

test('rulesSet refuses malformed proofs and changes outside the approved request', async () => {
  const change = {target: 'fixture.invalid', actionClass: 'read', decision: 'allow', scope: 'session'};
  const permanentChange = {...change, scope: 'all'};
  const edit = policyEdit('site', 'https://fixture.invalid', 'session', 'allow');
  const responses = [
    {ok: true, applied: 1},
    {ok: true, applied: 2, changes: [change]},
    {ok: true, applied: 1, changes: [{...change, target: 'other.invalid'}]},
    {ok: true, applied: 1, changes: [{...change, sessionException}]},
    {ok: true, applied: 1, changes: [{...change, policyEdit: sessionException}]},
    {ok: true, applied: 1, changes: [{...change, policyEdit: {...edit, statement: edit.statement.trimEnd()}}]},
    {ok: true, applied: 1, changes: [{...change, policyEdit: {...edit, signatureBase64: 'invalid!'}}]},
    {
      ok: true, applied: 1, changes: [{
        ...permanentChange, policyEdit: policyEdit('site', 'https://fixture.invalid', 'permanent', 'allow'), sessionException,
      }],
    },
  ];
  for (const response of responses) {
    const {host} = createHost(method => method === 'lifeCapabilities' ? capabilityResponse() : response);
    await withWindow(host, async () => {
      const {life} = extendPlatformPort(createCore(), nativeOptions);
      assert.deepEqual(await life.rulesSet({changes: [change, permanentChange]}), unavailable);
    });
  }
});

test('requests retain the validated values while capability discovery is pending', async () => {
  let negotiate;
  const {host, calls} = createHost((method, request) => {
    if (method === 'lifeCapabilities') return new Promise(resolve => { negotiate = resolve; });
    return {ok: true, applied: 1, changes: request.changes};
  });
  await withWindow(host, async () => {
    const {life} = extendPlatformPort(createCore(), nativeOptions);
    const change = {target: 'https://fixture.example', actionClass: 'read', decision: 'blocked', scope: 'session'};
    const pending = life.rulesSet({changes: [change]});
    change.decision = 'allow';
    negotiate(capabilityResponse());
    assert.deepEqual(await pending, {
      ok: true, applied: 1,
      changes: [{target: 'https://fixture.example', actionClass: 'read', decision: 'blocked', scope: 'session'}],
    });
    assert.equal(calls[1].request.changes[0].decision, 'blocked');
  });
});

test('an opt-out during discovery prevents dispatch', async () => {
  let enabled = true;
  const {host, calls} = createHost(() => {
    enabled = false;
    return capabilityResponse();
  });
  await withWindow(host, async () => {
    const {life} = extendPlatformPort(createCore(), {...nativeOptions, enabled: () => enabled});
    assert.deepEqual(await life.deviceRevokeSelf(), unsupported);
    assert.deepEqual(calls.map(call => call.method), ['lifeCapabilities']);
  });
});

test('requests and replies are retired when the workspace owner changes', async () => {
  const rule = {target: 'fixture.invalid', actionClass: 'read', decision: 'allow', scope: 'session'};
  for (const switchDuring of ['lifeCapabilities', 'rulesSet']) {
    let ownerSession = 'fixture-old-session';
    const {host, calls} = createHost(method => {
      if (method === switchDuring) ownerSession = 'fixture-new-session';
      return method === 'lifeCapabilities' ? capabilityResponse() : {
        ok: true, applied: 1,
        changes: [{
          ...rule, policyEdit: policyEdit('site', 'https://fixture.invalid', 'session', 'allow'), sessionException,
        }],
      };
    });
    await withWindow(host, async () => {
      const {life} = extendPlatformPort(createCore(), {enabled: () => true, ownerSession: () => ownerSession});
      assert.deepEqual(await life.rulesSet({changes: [rule]}), {ok: false, error: 'state_changed'});
      assert.deepEqual(calls.map(call => call.method),
        switchDuring === 'lifeCapabilities' ? ['lifeCapabilities'] : ['lifeCapabilities', 'rulesSet']);
    });
  }
});
