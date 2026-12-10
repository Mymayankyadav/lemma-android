import assert from 'node:assert/strict';
import { createHash, ECDH } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const [core, receipts] = process.argv.slice(2);
const { storeSignedPhoneResult } = await import(pathToFileURL(join(core, 'supabase/functions/mcp/browser-result-store.ts')));
const { signDeviceResults } = await import(pathToFileURL(join(core, 'tests/mcp/life/browser-approval-fixture.mjs')));
const fixtures = JSON.parse(await readFile(receipts, 'utf8'));
const spki = Buffer.from(fixtures.approval_spki, 'base64');
const compressed = ECDH.convertKey(spki.subarray(-65), 'prime256v1', undefined, undefined, 'compressed');
const enrollment = {
  enrollment_id: fixtures.enrollment, approval_key: `p256v1:${compressed.toString('base64url')}`,
  created_at: '2026-12-01T00:00:00Z', retired_at: null,
};

async function submit(example, bytes = example.wire, approval = enrollment) {
  const { authority, signResult } = signDeviceResults(example.owner, example.command);
  const caller = { p_owner: example.owner, p_auth_session: example.auth_session };
  let stored;
  const db = {
    async rpc(name, args) {
      // This fixture mocks result authority and persistence; it tests Core's signed-receipt
      // verification, not the real life_phone_result_authority/live_phone_command lookup.
      // A released waiting_for_owner call can still return HTTP 409 after Pause; that Core
      // contract gap is tracked separately in BUG2133 (lemma #2133).
      if (name === 'life_phone_result_authority') return { data: authority, error: null };
      if (name === 'life_browser_approval_authority') {
        assert.equal(args.p_enrollment, enrollment.enrollment_id);
        assert.equal(args.p_request_key, example.command.correlation_id);
        return { data: approval, error: null };
      }
      assert.equal(name, 'life_browser_record_safety_result');
      stored = args;
      return { data: true, error: null };
    },
  };
  const status = await storeSignedPhoneResult(db, caller, bytes, signResult(bytes), new AbortController().signal);
  return { status, stored };
}

for (const example of fixtures.cases) {
  const wire = JSON.parse(example.wire);
  const { status, stored } = await submit(example);
  assert.equal(status, 204, example.name);
  assert.equal(stored.p_outcome, wire.outcome);
  assert.deepEqual(stored.p_payload.results, wire.payload.results);
  if (example.name === 'payment') {
    assert.equal(stored.p_outcome, 'handed_over');
    assert.deepEqual(stored.p_payload.results, [{ step_index: 0, outcome: 'your_turn_payment' }]);
    assert.deepEqual(stored.p_payload.payment, { step_index: 0, origin: 'https://shop.example' });
  }
  if (!wire.payload.audit) {
    assert.equal(stored.p_payload.audit, undefined);
    continue;
  }
  assert.equal(wire.payload.results[0].outcome, 'filled');
  const signed = wire.payload.audit[0].approval;
  assert.equal(stored.p_payload.audit[0].approval.frame_sha256,
    createHash('sha256').update(signed.frame_json).digest('hex'));
  assert.equal(stored.p_payload.audit[0].approval.signature_der_base64, signed.signature_der_base64);
  assert.equal(JSON.stringify(stored).includes('frame_json'), false);
  assert.equal(JSON.stringify(stored).includes('VM-FIXTURE'), false);
  assert.equal((await submit(example, example.wire, { ...enrollment, retired_at: '2026-12-02T00:00:00Z' })).status, 400);

  delete wire.payload.audit;
  assert.equal((await submit(example, JSON.stringify(wire))).status, 400);
  const replaced = { ...example, command: structuredClone(example.command) };
  replaced.command.args.steps[0].target_ref = 'e2';
  assert.equal((await submit(replaced)).status, 400);
}
console.log('A19_CORE_RECEIPT_CONTRACT_PASS');
