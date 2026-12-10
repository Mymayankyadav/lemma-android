import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setImmediate } from 'node:timers/promises';
import test from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';

const site = 'https://general.fixture.invalid';
const route = 'postcheck-fixture';

function event() {
  let listener;
  return {
    addListener: next => { listener = next; },
    emit: (...args) => listener(...args),
  };
}

function deferred() {
  let resolve;
  const promise = new Promise(complete => { resolve = complete; });
  return { promise, resolve };
}

function auditReceipt(message) {
  return {
    id: message.id, epoch: message.epoch, auditRoute: message.auditRoute,
    ...(message.allow ? { audited: true } : { stored: true }),
  };
}

async function checkpoint(guard, id) {
  let timeout;
  try {
    return await Promise.race([
      guard.check(id),
      new Promise((_, reject) => {
        timeout = setTimeout(() => reject(new Error(`No guarded request proof for ${id}`)), 2_000);
      }),
    ]);
  } finally {
    clearTimeout(timeout);
  }
}

function transport(installGuard, auditStorage, nativeAudit) {
  const messages = [];
  const listeners = new Map();
  const requests = event();
  let epoch = 0;
  const port = {
    onMessage: event(),
    onDisconnect: event(),
    postMessage(message) {
      messages.push(message);
      if (message.type === 'listener-registered') {
        port.onMessage.emit({ type: 'audit-startup', auditRoute: route });
      }
      if (message.type === 'prepared') {
        port.onMessage.emit({ type: 'activate', epoch: message.epoch });
      }
      const key = message.type === 'configured' ? message.epoch : message.id;
      listeners.get(`${message.type}:${key}`)?.resolve(message);
    },
  };
  const expect = (type, key) => {
    const next = deferred();
    listeners.set(`${type}:${key}`, next);
    return next.promise;
  };
  installGuard({
    storage: { local: auditStorage() },
    webRequest: { onBeforeRequest: requests, onHeadersReceived: event(), onCompleted: event(), onErrorOccurred: event() },
    runtime: {
      connectNative: name => {
        assert.equal(name, 'lemma_guard');
        return port;
      },
      sendNativeMessage: (name, message) => {
        assert.equal(name, 'lemma_guard');
        assert.ok(message.type === 'audit-before-release' || message.type === 'audit-denial');
        return nativeAudit(message);
      },
    },
  }, { retry() {} });
  return {
    messages,
    configure(fields = {}) {
      const revision = String(++epoch);
      const ready = expect('configured', revision);
      port.onMessage.emit({
        type: 'configure', mode: 'drive', epoch: revision, auditRoute: route,
        site, safe: [], guarded: [], gatewayHosts: [], strictGet: true, ...fields,
      });
      return ready;
    },
    request(path, fields = {}) {
      return requests.emit({
        requestId: path, type: 'xmlhttprequest', method: 'GET', tabId: 1, url: site + path,
        originUrl: site + '/login', documentUrl: site + '/login',
        ...fields,
      });
    },
    check(id, fields = {}) {
      const reply = expect('drive-requests', id);
      port.onMessage.emit({
        type: 'check-drive-requests', id, epoch: String(epoch), auditRoute: route, ...fields,
      });
      return reply;
    },
    disconnect() { port.onDisconnect.emit(); },
  };
}

test('installed secure-fill post-check uses actual guarded request decisions', { timeout: 10_000 }, async t => {
  const preparer = fileURLToPath(new URL('../prepare-kit.sh', import.meta.url));
  const cache = mkdtempSync(join(tmpdir(), 'a19-postcheck-kit-'));
  t.after(() => rmSync(cache, { recursive: true, force: true }));
  const kit = execFileSync('bash', [preparer, cache, '--offline'], { encoding: 'utf8' }).trim();
  const { installGuard } = await import(pathToFileURL(join(kit, 'guard-extension/guard/src/main/assets/lemma-guard/guard.mjs')));
  const { auditStorage } = await import(pathToFileURL(join(kit, 'testing/guard/test-bridge.mjs')));

  await t.test('cookie-free document reads fail closed without a request-header hook', async () => {
    const audits = [];
    const guard = transport(installGuard, auditStorage, async message => {
      audits.push(message);
      return auditReceipt(message);
    });
    await guard.configure({ mode: 'read-document', document: site + '/document', omitCookies: true });
    assert.deepEqual(await guard.request('/document', { type: 'main_frame' }), { cancel: true });
    assert.equal(audits.length, 1);
    assert.equal(audits[0].type, 'audit-denial');
    assert.equal(audits[0].reason, 'lookup-cookie-hook');
  });

  await t.test('a denied focus request changes the proof before the owner sink records the staged denial', async () => {
    const entered = deferred();
    const stored = deferred();
    const recorded = deferred();
    const ownerAudit = [];
    const guard = transport(installGuard, auditStorage, async message => {
      assert.equal(message.reason, 'unclassified-get');
      entered.resolve();
      await stored.promise;
      void recorded.promise.then(() => ownerAudit.push(message));
      return auditReceipt(message);
    });
    await guard.configure();
    const armed = await checkpoint(guard, '1');
    assert.deepEqual(armed, { type: 'drive-requests', id: '1', epoch: '1', auditRoute: route, denials: '0' });

    const decision = guard.request('/focus-effect');
    try {
      await entered.promise;
      const finish = checkpoint(guard, '2');
      await setImmediate();
      assert.equal(guard.messages.some(message => message.type === 'drive-requests' && message.id === '2'), false);
      stored.resolve();
      assert.deepEqual(await decision, { cancel: true });
      const completed = await finish;
      assert.equal(completed.denials, '1');
      assert.deepEqual(ownerAudit, []);
      recorded.resolve();
      await recorded.promise;
      assert.equal(ownerAudit[0].type, 'audit-denial');
    } finally {
      stored.resolve();
      recorded.resolve();
    }
  });

  await t.test('an allowed request adds no denial and must have its pre-release audit', async () => {
    const entered = deferred();
    const recorded = deferred();
    const guard = transport(installGuard, auditStorage, async message => {
      assert.equal(message.type, 'audit-before-release');
      assert.equal(message.reason, 'trusted-get');
      entered.resolve();
      await recorded.promise;
      return auditReceipt(message);
    });
    await guard.configure({ safe: [{ method: 'GET', url: site + '/approved' }] });
    assert.equal((await checkpoint(guard, '1')).denials, '0');
    const decision = guard.request('/approved');
    try {
      await entered.promise;
      const finish = checkpoint(guard, '2');
      await setImmediate();
      assert.equal(guard.messages.some(message => message.type === 'drive-requests' && message.id === '2'), false);
      recorded.resolve();
      assert.deepEqual(await decision, { cancel: false });
      assert.equal((await finish).denials, '0');
    } finally {
      recorded.resolve();
    }
  });

  await t.test('a missing pre-release audit becomes a denied request in the post-check', async () => {
    const reasons = [];
    const guard = transport(installGuard, auditStorage, async message => {
      reasons.push(message.reason);
      return message.allow ? null : auditReceipt(message);
    });
    await guard.configure({ safe: [{ method: 'GET', url: site + '/approved' }] });
    assert.equal((await checkpoint(guard, '1')).denials, '0');
    assert.deepEqual(await guard.request('/approved'), { cancel: true });
    assert.deepEqual(reasons, ['trusted-get', 'audit-unavailable']);
    assert.equal((await checkpoint(guard, '2')).denials, '1');
  });

  await t.test('new unsettled requests cannot be mistaken for a clean proof', async () => {
    const entered = { allowed: deferred(), denied: deferred() };
    const settlement = { allowed: deferred(), denied: deferred() };
    const guard = transport(installGuard, auditStorage, async message => {
      const event = message.allow ? 'allowed' : 'denied';
      entered[event].resolve();
      await settlement[event].promise;
      return auditReceipt(message);
    });
    await guard.configure({ safe: [{ method: 'GET', url: site + '/approved' }] });
    const first = guard.request('/approved');
    await entered.allowed.promise;
    const finish = checkpoint(guard, '1');
    const second = guard.request('/new-effect');
    try {
      await entered.denied.promise;
      settlement.allowed.resolve();
      assert.deepEqual(await first, { cancel: false });
      assert.equal((await finish).denials, null);
      settlement.denied.resolve();
      assert.deepEqual(await second, { cancel: true });
      assert.equal((await checkpoint(guard, '2')).denials, '1');
    } finally {
      settlement.allowed.resolve();
      settlement.denied.resolve();
    }
  });

  await t.test('wrong routes, reconfiguration and a disconnected scope cannot return a usable proof', async () => {
    const entered = deferred();
    const stored = deferred();
    const guard = transport(installGuard, auditStorage, async message => {
      entered.resolve();
      await stored.promise;
      return auditReceipt(message);
    });
    await guard.configure();
    void guard.check('1', { auditRoute: 'another-sink' });
    void guard.check('7x');
    const decision = guard.request('/retired');
    try {
      await entered.promise;
      void guard.check('2');
      await guard.configure();
      void guard.check('3', { epoch: '1' });
      stored.resolve();
      assert.deepEqual(await decision, { cancel: true });
      assert.equal((await checkpoint(guard, '4')).denials, '0');
      guard.disconnect();
      void guard.check('5');
      await setImmediate();
      const ids = guard.messages.filter(message => message.type === 'drive-requests').map(message => message.id);
      assert.deepEqual(ids, ['4']);
    } finally {
      stored.resolve();
    }
  });
});
