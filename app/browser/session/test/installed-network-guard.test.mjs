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

  await t.test('parking a handoff aborts held work, never rearms the owner page and permits only trusted reads', async () => {
    let releaseOld;
    const guard = bridge(event => new Promise(resolve => {
      releaseOld = () => resolve({ id: event.id, epoch: event.epoch, decision: 'allow' });
    }));
    const save = request('/safe-save', { method: 'POST' });
    const cartWrite = request(cart, { method: 'POST' });
    const routes = {
      safe: [route(catalogue), { method: save.method, url: save.url }],
      guarded: [{ method: cartWrite.method, url: cartWrite.url, action: 'form.submit' }],
    };
    await drive(guard, { ...routes, ownerBootstrap: url(ownerPage) });
    await expectDecision(guard, request(ownerPage), true, 'owner-bootstrap');
    const oldWrite = guard.request(cartWrite);
    try {
      assert.equal(guard.holds.length, 1);
      await drive(guard, { ...routes, ownerPaymentParked: true });
      assert.deepEqual(await oldWrite, { cancel: true });
      assert.equal(guard.audits().at(-1).reason, 'scope-ended');
      await expectDecision(guard, request(ownerPage), false, 'owner-payment-parked');
      await expectDecision(guard, request(catalogue), true, 'trusted-get');
      await expectDecision(guard, save, false, 'owner-payment-parked');
      await expectDecision(guard, cartWrite, false, 'owner-payment-parked');
      assert.equal(guard.holds.length, 1);
    } finally {
      releaseOld?.();
    }
  });

  await t.test('parked checkout preserves trusted reads while payment proof is pending and revokes ownership after Stop', async () => {
    const gateway = 'https://secure.paypal.com/pay';
    let approved = false;
    const guard = bridge(unexpectedHold, {
      audit(event) {
        if (event.reason !== 'owner-payment-gateway') return receipt(event);
        const currentProof = approved;
        approved = false;
        return { ...receipt(event), audited: currentProof };
      },
    });
    await drive(guard, { ownerPaymentParked: true, safe: [route(catalogue)] });
    const checkout = request(gateway);
    await expectDecision(guard, request(catalogue), true, 'trusted-get');
    await expectDecision(guard, request(cart, { method: 'POST' }), false, 'owner-payment-parked');
    await expectDecision(guard, checkout, false, 'payment-gateway');
    guard.paymentOwner(1);
    await expectDecision(guard, checkout, false, 'payment-gateway');
    await expectDecision(guard, { ...checkout, tabId: 2 }, false, 'payment-gateway');
    await expectDecision(guard, request(catalogue), true, 'trusted-get');
    approved = true;
    await expectDecision(guard, request('http://secure.paypal.com/pay'), false, 'payment-gateway');
    assert.equal(approved, true, 'HTTP must not reach or consume a verified owner proof');
    await expectDecision(guard, request('http://secure.paypal.com/pay', { type: 'image' }), false, 'payment-gateway');
    assert.equal(approved, true, 'HTTP checkout resources must not reach owner proof');
    await expectDecision(guard, checkout, true, 'owner-payment-gateway');
    const oldEpoch = guard.audits().at(-1).epoch;
    await expectDecision(guard, checkout, false, 'payment-gateway');
    await guard.configure('stopped');
    await expectDecision(guard, checkout, false, 'stopped');
    await drive(guard);
    guard.paymentOwner(1, oldEpoch);
    await expectDecision(guard, checkout, false, 'payment-gateway');
  });

  await t.test('parked checkout admits the exact owner merchant hop before its gateway redirect', async () => {
    const hop = request('/b24/gateway-hop');
    const checkout = request('https://secure.paypal.com/pay');
    const guarded = request('/write');
    let now = 1_000;
    let nativeHop;
    const guard = bridge(unexpectedHold, {
      audit(event) {
        if (event.reason === 'owner-payment-merchant') {
          const verified = nativeHop?.url === event.paymentUrl && nativeHop.tab === event.paymentTabId &&
            now < nativeHop.expires && !nativeHop.used;
          if (verified) nativeHop.used = true;
          return { ...receipt(event), audited: verified };
        }
        if (event.reason === 'owner-payment-gateway') {
          return { ...receipt(event), audited: nativeHop?.used === true && event.paymentUrl === checkout.url };
        }
        return receipt(event);
      },
    });
    await drive(guard);
    await expectDecision(guard, hop, false, 'unclassified-get');
    await drive(guard, {
      ownerPaymentParked: true,
      guarded: [{ method: guarded.method, url: guarded.url, action: 'form.submit' }],
    });
    await expectDecision(guard, hop, false, 'owner-payment-parked');
    guard.paymentOwner(hop.tabId);
    await expectDecision(guard, hop, false, 'owner-payment-parked');
    await expectDecision(guard, checkout, false, 'payment-gateway');

    nativeHop = { url: hop.url, tab: hop.tabId, expires: 2_000, used: false };
    await expectDecision(guard, { ...hop, tabId: 2 }, false, 'owner-payment-parked');
    await expectDecision(guard, { ...hop, type: 'sub_frame' }, false, 'owner-payment-parked');
    await expectDecision(guard, { ...hop, method: 'POST' }, false, 'owner-payment-parked');
    await expectDecision(guard, request('/b24/gateway-hop?changed=1'), false, 'owner-payment-parked');
    await expectDecision(guard, request('https://outside.fixture.test/hop'), false, 'owner-payment-parked');
    await expectDecision(guard, guarded, false, 'owner-payment-parked');
    assert.equal(nativeHop.used, false);
    await expectDecision(guard, hop, true, 'owner-payment-merchant');
    const redacted = guard.audits().at(-1);
    assert.deepEqual([redacted.method, redacted.initiator, redacted.destination], [null, null, null]);
    await expectDecision(guard, hop, false, 'owner-payment-parked');
    await expectDecision(guard, checkout, true, 'owner-payment-gateway');

    nativeHop = { url: hop.url, tab: hop.tabId, expires: 2_000, used: false };
    now = 2_000;
    await expectDecision(guard, hop, false, 'owner-payment-parked');
    assert.equal(nativeHop.used, false);
  });

  await t.test('Stop invalidates a merchant hop while its audit is pending', async () => {
    const delayed = delayAudit('owner-payment-merchant');
    const guard = bridge(unexpectedHold, { audit: delayed.audit });
    const hop = request('/b24/gateway-hop');
    await drive(guard, { ownerPaymentParked: true });
    guard.paymentOwner(hop.tabId);
    const opening = guard.request(hop);
    try {
      assert.equal(delayed.pending?.paymentUrl, hop.url);
      await guard.configure('stopped');
      await expectDecision(guard, hop, false, 'stopped');
    } finally {
      delayed.release();
    }
    assert.deepEqual(await opening, { cancel: true });
    assert.equal(guard.audits().at(-1).reason, 'scope-ended');
  });

  await t.test('standalone Kit keeps its default GET handling', async () => {
    const guard = bridge(unexpectedHold);
    await guard.configure('drive', { site, safe: [], guarded: [], gatewayHosts: [] });
    await expectDecision(guard, request(catalogue), true, 'get');
  });
});
