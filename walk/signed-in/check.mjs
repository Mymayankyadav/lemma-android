// Looks at the disposable stack the way a phone does, before any emulator starts: through this run's proxy, by the app's own
// server name, with a stand-in phone (phone.mjs). Each line is one thing the walk needs; the first that fails ends the job.
//   node walk/signed-in/check.mjs --core <core checkout> --work <folder>
import {readFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {CORE_ORIGIN, PERSON, SWITCHES, main, option, stop} from './lib.mjs';
import * as phone from './phone.mjs';
import {live, sql, switches} from './seed.mjs';

/** The switches core's web app turns on with Beta testing (src/flags.ts, betaDefaults). */
export function betaSwitches(source) {
  const lists = [...source.matchAll(/betaDefaults\s*(?:=|,)\s*(\{[^}]*\})/g)].map(match => match[1]).join(' ');
  return SWITCHES.filter(name => new RegExp(`\\b${name}\\s*:\\s*true\\b`).test(lists));
}
export const publicKey = env => /^VITE_SUPABASE_PUBLISHABLE_KEY=(\S+)/m.exec(env)?.[1];

export async function check(core, work) {
  const state = JSON.parse(readFileSync(join(work, 'state.json'), 'utf8')), env = readFileSync(join(core, '.env.production'), 'utf8');
  const say = text => console.log(`check: ${text}`);
  const key = publicKey(env) ?? stop('core\'s .env.production names no public key; the app cannot be built');
  if (!env.includes(`VITE_SUPABASE_URL=${CORE_ORIGIN}`)) stop(`core's web build is made for another server than ${CORE_ORIGIN}, the one the walk stands in for`);
  const call = phone.client(state);
  const answer = await call('/__walk').catch(error => ({text: error.message}));
  if (answer.json?.walk !== state.nonce) stop(`this run's proxy did not answer for the server name (${String(answer.text).slice(0, 200)})`);
  say('the server name is answered by this run\'s proxy');

  const on = switches(), off = SWITCHES.filter(name => on[name] !== true), missing = SWITCHES.filter(name => !betaSwitches(readFileSync(join(core, 'src/flags.ts'), 'utf8')).includes(name));
  if (off.length) stop(`the server has these switches off for the made-up person: ${off.join(', ')}`);
  if (missing.length) stop(`Beta testing in this core does not turn these switches on: ${missing.join(', ')}. Use a newer core.`);
  say(`all ${SWITCHES.length} switches of waves 12 and 13 are on, on the server and with Beta testing in the app`);

  const session = await phone.signIn(call, key);
  if (session.user.id !== PERSON.id || !phone.nativeAccepts(session.access_token)) stop('the sign-in gave a session the phone\'s native code would refuse');
  say(`"Continue with Google" signs in ${PERSON.email}`);
  const device = await phone.enrol(call, key, session.access_token);
  const reported = await phone.reportCapabilities(call, key, session.access_token, device);
  if (reported.status !== 200 || reported.json?.driveTasks !== true) stop(`/mcp/life/device-result answered ${reported.status} ${reported.text.slice(0, 200)} instead of driveTasks: true. Are the edge functions running (docker logs)?`);
  say('an enrolled phone\'s report is answered with driveTasks: true');
  live(device.id);
  const planning = sql("select ref from walk.task where name = 'compare'");
  const task = await phone.drive(call, key, session.access_token, device, planning, 'status');
  if (task.state !== 'planning') stop(`the phone's Drive status answered "${task.state}" for the task in planning`);
  say('the phone\'s signed Drive request is answered with the seeded task');
}

if (import.meta.url === `file://${process.argv[1]}`) await main(() =>
  check(resolve(option('core') ?? stop('name the core checkout with --core')), resolve(option('work', 'build/signed-in'))));
