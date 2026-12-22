// Shared by the signed-in walk (walk/signed-in): names, limits and small helpers. No secret is kept here: the keys of
// the disposable stack are made on every run.
import {execFileSync, spawnSync} from 'node:child_process';

/** The address the app and its native code are built with. In the signed-in walk it always means the local stack. */
export const CORE_HOST = 'yemqnhnztlbyxmjxidis.supabase.co';
export const CORE_ORIGIN = `https://${CORE_HOST}`;
export const PROJECT = 'lemma-walk';
export const NETWORK = 'lemma-walk';
export const BRIDGE = 'lemma-walk0';
export const SUBNET = '172.31.53.0/24';
export const API_PORT = 54321;
export const DB_PORT = 54322;
export const MAIL_PORT = 54324;
/** Where the proxy listens on the runner; the emulator reaches the runner at 10.0.2.2. */
export const PROXY_PORT = 8443;
export const EMULATOR_HOST = '10.0.2.2';
/** The made-up person. The address is under .test, which can never be a real mailbox. */
export const PERSON = {id: 'a53a53a5-0000-4000-8000-000000000001', email: 'asha.rao@walk.test', name: 'Asha Rao', zone: 'Asia/Kolkata'};

/** The debug walk build (scripts/build-community-android.sh --canary-debug): the only build the walk installs. */
export const PACKAGE = 'io.github.mymayankyadav.lemma.canary';
export const TEST_PACKAGE = `${PACKAGE}.test`;
export const CLASSES = 'io.github.mymayankyadav.lemma';
/** The fixture site (walk/fixtures/serve.mjs) on the runner. */
export const FIXTURE_PORT = 8765;
/** The runner account that owns the emulator and adb. It can reach this machine and nothing else (runner.mjs). */
export const WALK_USER = 'lemma-walk';
/** Waves 12 and 13. The web app turns them all on with Beta testing; the server reads its own copy for each person. */
export const SWITCHES = ['workflows', 'workflowHosts', 'actionBar', 'actionBarAgents', 'universalSearch', 'customViews', 'tutorWidgets',
  'fileIntake', 'money', 'moneyEvidence', 'driveTasks'];
export const BETA_KEY = 'lemma.v7.beta-testing';

/** "--name value" from the command line. */
export const option = (name, fallback) => {
  const index = process.argv.indexOf(`--${name}`);
  return index > 0 ? process.argv[index + 1] : fallback;
};
/** Runs a command-line entry and ends with one readable line when the walk has to stop. */
export async function main(work) {
  try { await work(); } catch (error) {
    console.error(error instanceof Stop ? `::error::signed-in walk: ${error.message}` : error);
    process.exit(1);
  }
}

export class Stop extends Error {}
/** Ends the walk's set-up with one plain sentence: what is wrong and what to look at. */
export const stop = message => { throw new Stop(message); };

export function run(command, args, options = {}) {
  const result = spawnSync(command, args, {encoding: 'utf8', maxBuffer: 256 * 1024 * 1024, ...options});
  if (result.error) stop(`${command} could not start: ${result.error.message}`);
  if (result.status !== 0 && !options.allowFailure) {
    const last = text => (text ?? '').trim().split('\n').slice(-12).join('\n');
    const tail = [last(result.stdout), last(result.stderr)].filter(Boolean).join('\n--- errors ---\n');
    stop(`${command} ${args.slice(0, 4).join(' ')} ended with ${result.status}:\n${tail}`);
  }
  return result;
}
export const output = (command, args, options) => run(command, args, options).stdout.trim();
/** Root on the runner (GitHub's runners allow sudo without a password); as root already, no sudo. */
export const root = (command, args, options) => process.getuid?.() === 0
  ? run(command, args, options) : run('sudo', ['-n', command, ...args], options);

export const has = command => {
  try { execFileSync('sh', ['-c', `command -v ${command}`], {stdio: 'ignore'}); return true; } catch { return false; }
};
