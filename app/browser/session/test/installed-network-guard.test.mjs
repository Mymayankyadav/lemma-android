// LEMMA_BROWSER_KIT_REPOSITORY=/path/to/lemma-browser node --test app/browser/session/test/installed-network-guard.test.mjs
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';

const site = 'https://shop.fixture.test';
const catalogue = '/catalogue?section=books';
const cart = '/mutate/cart';
const ownerPage = '/selected?page=1';
const url = path => new URL(path, site).href;
const route = path => ({ method: 'GET', url: url(path) });
const receipt = event => ({ id: event.id, epoch: event.epoch, audited: true });
const blockRule = event => ({ id: event.id, epoch: event.epoch, decision: 'blocked' });

function request(path, changes = {}) {
  return {
    ...route(path), type: 'main_frame', tabId: 1, requestId: 'fixture-request',
    originUrl: url('/current'), documentUrl: url('/current'), ...changes,
  };
}

function drive(guard, fields = {}) {
  return guard.configure('drive', { site, safe: [], guarded: [], gatewayHosts: [], strictGet: true, ...fields });
}

async function expectDecision(guard, details, allow, reason) {
  assert.deepEqual(await guard.request(details), { cancel: !allow });
  const audit = guard.audits().at(-1);
  assert.equal(audit.allow, allow);
  assert.equal(audit.reason, reason);
  assert.equal(audit.type, allow ? 'audit-before-release' : 'audit-denial');
}

function delayAudit(reason) {
  let pending;
  let resolve;
  return {
    audit(event) {
      if (!event.allow || event.reason !== reason) return receipt(event);
      assert.equal(pending, undefined, 'only one request should reach pre-release audit');
      pending = event;
      return new Promise(done => { resolve = done; });
    },
    get pending() { return pending; },
    release() { if (pending) resolve(receipt(pending)); },
  };
}

test('installed network guard', async t => {
  const preparer = fileURLToPath(new URL('../prepare-kit.sh', import.meta.url));
  const cache = mkdtempSync(join(tmpdir(), 'af1-guard-test-'));
  t.after(() => rmSync(cache, { recursive: true, force: true }));
  const kit = execFileSync('bash', [preparer, cache, '--offline'], { encoding: 'utf8' }).trim();
  const { bridge } = await import(pathToFileURL(join(kit, 'testing/guard/test-bridge.mjs')).href);
  const unexpectedHold = () => assert.fail('This request should not reach a held rule decision');

  await t.test('an exact trusted read waits for its pre-release audit', async () => {
    const delayed = delayAudit('trusted-get');
    const guard = bridge(unexpectedHold, { audit: delayed.audit });
    await drive(guard, { safe: [route(catalogue)] });
    let released = false;
    const decision = guard.request(request(catalogue)).then(result => {
      released = true;
      return result;
    });
    try {
      assert.equal(delayed.pending?.type, 'audit-before-release');
      await Promise.resolve();
      assert.equal(released, false);
      assert.equal(guard.audits().length, 0);
    } finally {
      delayed.release();
    }
    assert.deepEqual(await decision, { cancel: false });
    assert.equal(guard.audits().at(-1).reason, 'trusted-get');
  });

  await t.test('unclassified GETs, subresources and redirect targets are denied', async () => {
    const guard = bridge(unexpectedHold);
    const otherSite = 'https://outside.fixture.test/catalogue';
    await drive(guard, { safe: [route(catalogue), route(otherSite)] });
    await expectDecision(guard, request(cart), false, 'unclassified-get');
    await expectDecision(guard, request('/badge', { type: 'image' }), false, 'unclassified-get');
    await expectDecision(guard, request(catalogue + '&page=2'), false, 'unclassified-get');
    await expectDecision(guard, request(catalogue, { originUrl: otherSite }), false, 'unclassified-get');
    await expectDecision(guard, request(catalogue, { documentUrl: otherSite }), false, 'unclassified-get');
    await expectDecision(guard, request(otherSite), false, 'unclassified-get');
    const initial = request(catalogue);
    await expectDecision(guard, initial, true, 'trusted-get');
    // Gecko presents a redirected URL to the same request listener with the same request ID.
    await expectDecision(guard, { ...initial, url: url(cart) }, false, 'unclassified-get');
    assert.deepEqual(guard.holds, []);
  });

  await t.test('guarded, payment and WebSocket decisions take precedence', async () => {
    const guard = bridge(blockRule);
    const gateway = 'https://secure.paypal.com/pay';
    await drive(guard, {
      safe: [route(cart), route('/checkout'), route(gateway), route(catalogue)],
      guarded: [
        { ...route(cart), action: 'form.submit' },
        { ...route('/checkout'), action: 'payment' },
      ],
      ownerBootstrap: url(cart),
    });
    await expectDecision(guard, request(cart), false, 'rule-block');
    await expectDecision(guard, request('/checkout'), false, 'payment-gateway');
    await expectDecision(guard, request(gateway), false, 'payment-gateway');
    await expectDecision(guard, request(catalogue, { type: 'websocket' }), false, 'websocket');
    assert.deepEqual(guard.holds.map(event => event.action), ['form.submit']);
  });

  await t.test('owner bootstrap admits only the exact HTTPS main frame once', async () => {
    const delayed = delayAudit('owner-bootstrap');
    const guard = bridge(blockRule, { audit: delayed.audit });
    await drive(guard, { ownerBootstrap: url(ownerPage) });
    await expectDecision(guard, request(ownerPage, { method: 'POST' }), false, 'rule-block');
    await expectDecision(guard, request(ownerPage, { type: 'sub_frame' }), false, 'unclassified-get');
    await expectDecision(guard, request(ownerPage, { tabId: -1 }), false, 'unclassified-get');
    await expectDecision(guard, request(ownerPage + '&extra=1'), false, 'unclassified-get');
    await expectDecision(guard, request(url(ownerPage).replace('https:', 'http:')), false, 'unclassified-get');
    const nativeLoad = request(ownerPage, { originUrl: undefined, documentUrl: undefined });
    const decision = guard.request(nativeLoad);
    try {
      assert.equal(delayed.pending?.type, 'audit-before-release');
      await expectDecision(guard, { ...nativeLoad, requestId: 'second-load' }, false, 'unclassified-get');
    } finally {
      delayed.release();
    }
    assert.deepEqual(await decision, { cancel: false });
    await expectDecision(guard, nativeLoad, false, 'unclassified-get');
  });

  await t.test('an unsuccessful bootstrap audit does not rearm the owner page', async () => {
    const guard = bridge(unexpectedHold, {
      audit: event => ({ ...receipt(event), audited: !event.allow }),
    });
    await drive(guard, { ownerBootstrap: url(ownerPage) });
    await expectDecision(guard, request(ownerPage), false, 'audit-unavailable');
    await expectDecision(guard, request(ownerPage), false, 'unclassified-get');
  });

  await t.test('retired bootstrap and stale configuration cannot release work after resume', async () => {
    const delayed = delayAudit('owner-bootstrap');
    const guard = bridge(unexpectedHold, { audit: delayed.audit });
    await drive(guard, { ownerBootstrap: url(ownerPage) });
    const oldRequest = guard.request(request(ownerPage));
    try {
      assert.equal(delayed.pending?.type, 'audit-before-release');
      await guard.configure('stopped');
      await expectDecision(guard, request(ownerPage), false, 'stopped');
      await drive(guard, { safe: [route(catalogue)] });
      await expectDecision(guard, request(ownerPage), false, 'unclassified-get');

      let staleActivated = false;
      drive(guard, { ownerBootstrap: url(ownerPage), epoch: delayed.pending.epoch }).then(() => {
        staleActivated = true;
      });
      await expectDecision(guard, request(ownerPage), false, 'unclassified-get');
      assert.equal(staleActivated, false);
      await expectDecision(guard, request(catalogue), true, 'trusted-get');
    } finally {
      delayed.release();
    }
    assert.deepEqual(await oldRequest, { cancel: true });
    assert.equal(guard.audits().at(-1).reason, 'scope-ended');
  });

  await t.test('standalone Kit keeps its default GET handling', async () => {
    const guard = bridge(unexpectedHold);
    await guard.configure('drive', { site, safe: [], guarded: [], gatewayHosts: [] });
    await expectDecision(guard, request(catalogue), true, 'get');
  });

  await t.test('site access admits only an exact trusted route with current native origin rules', async () => {
    const destination = 'https://approved.fixture.test/catalogue';
    let granted = false;
    const guard = bridge(event => ({ id: event.id, epoch: event.epoch,
      decision: granted && event.action === 'a20.safe-read' ? 'allow' : 'blocked' }));
    await drive(guard, { siteAccess: true, safe: [{ method: 'GET', url: destination }] });
    await expectDecision(guard, request(destination), false, 'rule-block');
    granted = true;
    await expectDecision(guard, request(destination), true, 'rule-allow');
    assert.equal(guard.holds.at(-1).initiator, site);
    assert.equal(guard.holds.at(-1).destination, 'https://approved.fixture.test');
    assert.equal(guard.holds.at(-1).action, 'a20.safe-read');
    await expectDecision(guard, request(destination + '?changed=1'), false, 'unclassified-get');
    await expectDecision(guard, request(destination, { documentUrl: 'https://different.fixture.test/page' }), false, 'unclassified-get');
    await expectDecision(guard, request(destination, { method: 'POST' }), false, 'rule-block');
    assert.equal(guard.holds.at(-1).action, 'form.submit');
    granted = false;
    await expectDecision(guard, request(destination), false, 'rule-block');
  });

  await t.test('the shipping empty route catalog cannot turn an origin grant into an unclassified GET permission', async () => {
    const guard = bridge(event => ({ id: event.id, epoch: event.epoch, decision: 'allow' }));
    await drive(guard, { siteAccess: true, ownerBootstrap: url(ownerPage) });
    await expectDecision(guard, request(ownerPage, { originUrl: undefined, documentUrl: undefined }), true, 'owner-bootstrap');
    await expectDecision(guard, request('https://approved.fixture.test/catalogue'), false, 'unclassified-get');
    assert.deepEqual(guard.holds, [], 'the missing route authority precedes even an allowed native origin decision');
  });

  await t.test('a revoked grant cannot release a previously allowed foreign route after audit', async () => {
    const destination = 'https://approved.fixture.test/catalogue';
    let granted = true;
    let pending;
    let finishAudit;
    const guard = bridge(event => ({ id: event.id, epoch: event.epoch, decision: granted ? 'allow' : 'blocked' }), {
      audit: event => {
        if (!event.allow) return receipt(event);
        pending = event;
        return new Promise(resolve => { finishAudit = () => resolve({ ...receipt(event), audited: granted }); });
      },
    });
    await drive(guard, { siteAccess: true, safe: [{ method: 'GET', url: destination }] });
    const result = guard.request(request(destination));
    while (!pending) await new Promise(resolve => setImmediate(resolve));
    assert.equal(pending.action, 'a20.safe-read', 'the native pre-release check must retain the trusted request classification');
    granted = false;
    finishAudit();
    assert.deepEqual(await result, { cancel: true });
    assert.equal(guard.audits().at(-1).reason, 'audit-unavailable');
  });
});
