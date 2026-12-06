import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';

function requiredPath(variable) {
  assert(process.env[variable], 'Set ' + variable + ' to run the Core contract fixture');
  return resolve(process.env[variable]);
}

const core = requiredPath('AF2_CORE_CHECKOUT');
const {PGlite} = await import(pathToFileURL(requiredPath('PGLITE_MODULE')).href);
const read = path => readFileSync(resolve(core, path), 'utf8');
const fixture = name => read('tests/mcp/sql/fixtures/life/' + name);
const migration = name => read('supabase/migrations/' + name);
const db = await PGlite.create();

try {
  const owner = fixture('owner.sql')
    .replace(/^\\ir (?:\.\.\/){5}supabase\/migrations\/([a-z0-9_]+\.sql)$/gm, (_, name) => migration(name))
    .replace(/^\\set .*$/gm, '')
    // PGlite's in-process client reports loopback and the default database name.
    .replace('inet_client_addr() is not null', "inet_client_addr() is distinct from inet '127.0.0.1'")
    .replace(/^     or current_database\(\) !~ .*$/m, "     or current_database() <> 'postgres'");
  await db.exec(owner);
  await db.exec(migration('20261218022600_life_03_data.sql'));
  await db.exec(read('supabase/tests/life_03_data.sql').replace(/^\\echo .*$/gm, ''));
  await mailContract();
  await dailyContracts();
} finally {
  await db.close();
}

function asOwner(owner, run, oauth = false) {
  return db.transaction(async tx => {
    await tx.exec('set local role authenticated');
    await tx.query('select life_test.claim($1,$2)', [owner, oauth]);
    return run(tx);
  });
}

function asAnon(run) {
  return db.transaction(async tx => {
    await tx.exec('set local role anon');
    return run(tx);
  });
}

async function mailContract() {
  const key = 'imsc:fixture:77:42';
  const received = new Date();
  const expires = new Date(received.getTime() + 90 * 86400000);
  const frame = {
    p: {
      operation: 'save',
      resource: 'life_mail_messages',
      operationId: '8ada80d2-c5d5-4a92-9049-427ba5d84134',
      patch: {
        message_key: key,
        dedupe_key: key,
        subject: 'Fixture subject',
        snippet: '',
        received_at: received.toISOString(),
        expires_at: expires.toISOString(),
      },
    },
  };
  const save = async tx =>
    (await tx.query('select public.life_command(p => $1::jsonb) as receipt', [JSON.stringify(frame.p)])).rows[0].receipt;
  const index = tx => tx.query(
    'select message_key, dedupe_key, subject, snippet, (expires_at - received_at = interval \'90 days\') as retention ' +
    'from public.life_mail_messages where message_key = $1', [key]);
  const receipt = await asOwner('owner', save);
  assert.equal(receipt.status, 'applied');
  assert.equal(receipt.operationId, frame.p.operationId);
  assert.match(receipt.id, /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/);
  assert.deepEqual(await asOwner('owner', save), receipt);
  assert.deepEqual((await asOwner('owner', index)).rows, [
    {message_key: key, dedupe_key: key, subject: 'Fixture subject', snippet: '', retention: true},
  ]);
  assert.deepEqual((await asOwner('other', index)).rows, []);
  await assert.rejects(asOwner('owner', save, true), {code: '42501'});
  await assert.rejects(asAnon(save), {code: '42501'});
  console.log('A12 mail writer | Core fixture, applied receipt, replay and owner RLS passed');
}

async function dailyContracts() {
  const legacy = migration('20261218005700_money_08_chat_and_execution.sql');
  const view = /^create view public\.inbox_items_v\b[\s\S]*?^grant select on public\.inbox_items_v to authenticated;/m.exec(legacy);
  assert(view, 'The Core Inbox fixture requires the original view');
  await db.exec(fixture('inbox.sql').replace(/^\\ir original-inbox-view.sql$/m, () => view[0]));
  await db.exec(migration('20261218022700_life_04_memory_inbox.sql'));
  await db.exec(migration('20261218023000_life_05_capture.sql'));
  const {rows: [writers]} = await db.query(
    "select to_regprocedure('public.life_upsert_health_day(date,integer,integer,integer)') is not null as health, " +
    "to_regprocedure('public.life_upsert_usage_day(date,jsonb)') is not null as usage");
  if (writers.health) await healthContract();
  else console.log('A13 SQL unavailable | this Core checkout has no life_upsert_health_day writer');
  if (writers.usage) await usageContract();
  else console.log('A14 SQL unavailable | this Core checkout has no life_upsert_usage_day writer');
}

async function healthContract() {
  const save = (tx, offset, steps, sleep, exercise) => tx.query(
    'select current_date::text as day, public.life_upsert_health_day(' +
    'p_day => current_date + $1::integer, p_steps => $2::integer, ' +
    'p_sleep_minutes => $3::integer, p_exercise_minutes => $4::integer) as receipt',
    [offset, steps, sleep, exercise]);
  const daily = tx => tx.query('select steps, sleep_minutes, exercise_minutes from public.life_health_daily');
  const {rows: [first]} = await asOwner('owner', tx => save(tx, 0, null, 1500, 1500));
  assert.deepEqual(first.receipt, {day: first.day});
  assert.deepEqual((await asOwner('owner', daily)).rows, [
    {steps: null, sleep_minutes: 1500, exercise_minutes: 1500},
  ]);
  await asOwner('owner', tx => save(tx, 0, 200, null, 15));
  await assert.rejects(asOwner('owner', tx => save(tx, -31, 200, null, 15)), {code: '22023'});
  await assert.rejects(asAnon(tx => save(tx, 0, 200, null, 15)), {code: '42501'});
  await assert.rejects(asOwner('owner', tx => save(tx, 0, 200, null, 15), true), {code: '42501'});
  assert.deepEqual((await asOwner('owner', daily)).rows, [
    {steps: 200, sleep_minutes: null, exercise_minutes: 15},
  ]);
  assert.deepEqual((await asOwner('other', daily)).rows, []);
  console.log('A13 health writer | day upsert, missing metrics, 25-hour day, date bound and owner RLS passed');
}

async function usageContract() {
  const save = (tx, offset, rows) => tx.query(
    'select current_date::text as day, ' +
    'public.life_upsert_usage_day(p_day => current_date + $1::integer, p_rows => $2::jsonb) as receipt',
    [offset, JSON.stringify(rows)]);
  const daily = tx => tx.query('select dimension, key, minutes from public.life_usage_daily order by dimension, key');
  const app = {dimension: 'app', key: 'com.example.fixture', minutes: 40};
  const category = {dimension: 'category', key: 'fitness', minutes: 1500};
  const replacement = {dimension: 'category', key: 'social', minutes: 35};
  const {rows: [first]} = await asOwner('owner', tx => save(tx, 0, [app, category]));
  assert.deepEqual(first.receipt, {day: first.day, row_count: 2});
  assert.deepEqual((await asOwner('owner', daily)).rows, [app, category]);
  await asOwner('owner', tx => save(tx, 0, [replacement]));
  await assert.rejects(asOwner('owner', tx => save(tx, 0, [category, category])), {code: '22023'});
  await assert.rejects(asOwner('owner', tx => save(tx, 2, [category])), {code: '22023'});
  await assert.rejects(asAnon(tx => save(tx, 0, [category])), {code: '42501'});
  await assert.rejects(asOwner('owner', tx => save(tx, 0, [category]), true), {code: '42501'});
  assert.deepEqual((await asOwner('owner', daily)).rows, [replacement]);
  assert.deepEqual((await asOwner('other', daily)).rows, []);
  console.log('A14 usage writer | app and category rows, replacement, duplicate and date bounds, and owner RLS passed');
}
