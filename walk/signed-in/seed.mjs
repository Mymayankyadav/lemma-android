// Puts the made-up person (Asha Rao) into the disposable stack: the same rows on every run, dated around today.
//   node walk/signed-in/seed.mjs --core <core checkout> --work <folder>        everything, from empty
//   node walk/signed-in/seed.mjs --live [--device <id>]                       only what expires: the open Drive and its waits
//   node walk/signed-in/seed.mjs --fill <task>                                what an assistant adds to a task made on the phone
import {spawnSync} from 'node:child_process';
import {readFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {API_PORT, PERSON, PROJECT, SWITCHES, main, option, stop} from './lib.mjs';
import {plansSql} from './seed/plans.mjs';
import {insertSql, studyRows, id} from './seed/study.mjs';

const here = new URL('./seed/', import.meta.url);
const file = name => readFileSync(new URL(name, here), 'utf8');

/** SQL inside the stack's own database container; there is no address to get wrong. */
export function sql(text, variables = {}, role = 'postgres') {
  const result = spawnSync('docker', ['exec', '-i', '-e', 'PGPASSWORD=postgres', `supabase_db_${PROJECT}`, 'psql', '-h', '127.0.0.1', '-U', role, '-d', 'postgres',
    '-X', '-q', '-A', '-t', '-v', 'ON_ERROR_STOP=1', ...Object.entries(variables).flatMap(([key, value]) => ['-v', `${key}=${value}`]), '-f', '-'],
  {input: text, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024});
  if (result.status !== 0) stop(`the seed stopped in the database: ${(result.stderr || result.stdout).trim().split('\n').slice(0, 6).join('\n').slice(0, 900)}`);
  return result.stdout.trim();
}

async function createPerson(keys) {
  const response = await fetch(`http://127.0.0.1:${API_PORT}/auth/v1/admin/users`, {
    method: 'POST', headers: {'content-type': 'application/json', apikey: keys.service, authorization: `Bearer ${keys.service}`},
    body: JSON.stringify({id: PERSON.id, email: PERSON.email, email_confirm: true, user_metadata: {full_name: PERSON.name, name: PERSON.name}}),
  });
  if (!response.ok) stop(`the local sign-in service did not create the made-up person: ${response.status} ${(await response.text()).slice(0, 200)}`);
}

export async function seed(core, work) {
  const {keys} = JSON.parse(readFileSync(join(work, 'state.json'), 'utf8'));
  const began = Date.now();
  sql(file('reset.sql'), {}, 'supabase_admin');
  await createPerson(keys);
  const fixture = JSON.parse(readFileSync(join(core, 'src/data/demo/fixture.json'), 'utf8'));
  // The seed's own sign-in: some commands check that their session exists. It is not the one the phone gets.
  const variables = {user: PERSON.id, zone: PERSON.zone, session: id('seed-session')};
  sql(`insert into auth.sessions(id, user_id, created_at, updated_at) values (:'session', :'user', now(), now());`, variables, 'supabase_admin');
  sql(insertSql(studyRows(fixture, PERSON.id, Date.now())));
  sql(file('person.sql'), {...variables, flags: JSON.stringify(Object.fromEntries([...SWITCHES, 'life', 'reader', 'researchRuns'].map(name => [name, true])))});
  sql(file('drive.sql'), variables);
  workflows();
  console.log(`seed: ${PERSON.name} is in the local stack (${((Date.now() - began) / 1000).toFixed(1)} s)`);
}

/** The published workflows. Publishing the same plan again changes nothing. */
export function workflows() {
  sql(plansSql());
  sql(file('workflows.sql'), {user: PERSON.id, session: id('seed-session')});
}

/** The Drive that is on, and what waits in it; for the phone that enrolled last, or for the one named. */
export function live(device = '') {
  sql(file('live.sql'), {user: PERSON.id, session: id('seed-session'), device});
  sql(file('runs.sql'), {user: PERSON.id, session: id('seed-session')});
  console.log('seed: the open Drive and its waiting decision are fresh (good for 29 minutes)');
}

/** The app only shows a task it made itself since it started, so the walk makes one on the phone and this adds the other
 *  side: Claude as Main with messages and files, and a second assistant that waits for the person's yes. */
export function fill(task) {
  sql(file('fill.sql'), {user: PERSON.id, session: id('seed-session'), task});
}

/** The task the phone made last, or an empty string. */
export const phoneTask = () => sql(`select t.ref from lemma_life.drive_tasks t where t.user_id = '${PERSON.id}'
  and t.state = 'planning' and t.ref not in (select ref from walk.task) order by t.retention_until desc limit 1;`);

/** The phones the person enrolled that said they can run Drive tasks, newest first: [{device, reported}]. */
export const phones = () => JSON.parse(sql(`select coalesce(json_agg(json_build_object('device', c.device_id, 'reported', c.reported_at) order by c.reported_at desc), '[]')
  from lemma_life.drive_device_capabilities c join public.app_devices d on d.id = c.device_id
  where d.user_id = '${PERSON.id}' and 'drive_task_v1' = any(c.capabilities);`));

/** The person's switches as the server reads them. */
export const switches = () => JSON.parse(sql(`select flags from public.settings where user_id = '${PERSON.id}';`) || '{}');

if (import.meta.url === `file://${process.argv[1]}`) await main(async () => {
  if (process.argv.includes('--live')) live(option('device'));
  else if (option('fill')) fill(option('fill'));
  else await seed(resolve(option('core') ?? stop('name the core checkout with --core')), resolve(option('work') ?? stop('name the work folder with --work')));
});
