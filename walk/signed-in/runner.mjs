// The runner's own barrier. The emulator and adb run as a separate account that can reach this machine and nothing else,
// so whatever the emulator does while it starts, before its own network is closed (emulator.mjs), stays on the runner.
//   node walk/signed-in/runner.mjs close --work <folder>      make the account and its rules, then prove them
//   node walk/signed-in/runner.mjs prove --work <folder>      prove them again (the server name's answer needs the proxy)
//   node walk/signed-in/runner.mjs open                       take the rules away
// Run a program as that account with: sudo -n setpriv --reuid <uid> --regid <gid> --clear-groups <program>
import {resolve4} from 'node:dns/promises';
import {readFileSync, writeFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {CORE_HOST, WALK_USER, has, main, option, output, root, run, stop} from './lib.mjs';
import {client} from './phone.mjs';

const CHAIN = 'LEMMA_WALK';
/** Public addresses that are not the project's: tried first, so the real one is only tried once these are refused. */
export const PUBLIC = ['1.1.1.1:443', '8.8.8.8:53'];

/** The rules for one address family: name look-ups and everything that leaves this machine are refused. */
export function rules(uid) {
  return [['-N', CHAIN], ['-A', CHAIN, '-p', 'udp', '--dport', '53', '-j', 'REJECT'], ['-A', CHAIN, '-p', 'tcp', '--dport', '53', '-j', 'REJECT'],
    ['-A', CHAIN, '-o', 'lo', '-j', 'ACCEPT'], ['-A', CHAIN, '-j', 'REJECT'],
    ['-I', 'OUTPUT', '1', '-m', 'owner', '--uid-owner', String(uid), '-j', CHAIN]];
}
/** Whether "iptables -S" still shows them, the account's rule first in OUTPUT. */
export function rulesHold(listing, uid) {
  const lines = listing.split('\n').map(line => line.trim());
  const first = lines.find(line => line.startsWith('-A OUTPUT '));
  const chain = lines.filter(line => line.startsWith(`-A ${CHAIN} `));
  return first === `-A OUTPUT -m owner --uid-owner ${uid} -j ${CHAIN}` && chain.at(-1)?.startsWith(`-A ${CHAIN} -j REJECT`) &&
    chain.filter(line => line.endsWith('-j ACCEPT')).join() === `-A ${CHAIN} -o lo -j ACCEPT`;
}

const account = () => { const found = run('id', ['-u', WALK_USER], {allowFailure: true}); return found.status === 0 ? Number(found.stdout) : null; };
const uid = () => Number(option('uid')) || account();
export const asWalkUser = (command, args, options) => {
  const id = uid();
  if (!id) stop(`there is no account ${WALK_USER} on this machine: run "runner.mjs close" first`);
  const group = option('uid') ? id : output('id', ['-g', WALK_USER]);
  return root('setpriv', ['--reuid', String(id), '--regid', String(group), '--clear-groups', command, ...args], options);
};

export function open() {
  const id = uid();
  for (const tool of ['iptables', 'ip6tables']) {
    if (id) root(tool, ['-w', '-D', 'OUTPUT', '-m', 'owner', '--uid-owner', String(id), '-j', CHAIN], {allowFailure: true});
    root(tool, ['-w', '-F', CHAIN], {allowFailure: true});
    root(tool, ['-w', '-X', CHAIN], {allowFailure: true});
  }
}

export async function close(work) {
  if (!has('setpriv')) stop('setpriv (util-linux) is missing on this runner');
  if (!uid()) root('useradd', ['--create-home', '--user-group', '--shell', '/bin/bash', WALK_USER]);
  open();
  for (const tool of ['iptables', 'ip6tables']) for (const rule of rules(uid())) root(tool, ['-w', ...rule]);
  // Where the app's server name really leads, only so that the walk can prove it is out of reach. A look-up, no contact.
  const real = await resolve4(CORE_HOST).catch(error => stop(`${CORE_HOST} could not be looked up, so the walk cannot prove it is out of reach: ${error.code}`));
  writeFileSync(join(work, 'outside.json'), JSON.stringify({real}));
}

/** Runs as the walk's account, from the command line itself: that account may not be able to read this folder. It opens
 *  connections one after the other, sends nothing, and ends with 3 as soon as one is made. */
export const TRY = `const {connect} = require('node:net'); (async () => { const said = [];
  for (const place of process.argv.slice(1)) { const [host, port] = place.split(':');
    const result = await new Promise(done => { const socket = connect({host, port: Number(port), timeout: 5000});
      const end = text => { socket.destroy(); done(text); };
      socket.once('connect', () => end('reached')).once('timeout', () => end('no answer in 5 s')).once('error', error => end(error.code ?? error.message)); });
    said.push(place + ' ' + result);
    if (result === 'reached') { console.log(said.join(', ')); process.exit(3); } }
  console.log(said.join(', ')); })();`;

/** As the walk's account: outside is refused, the server name is this run's proxy. */
export function prove(work, {proxy = true} = {}) {
  for (const tool of ['iptables', 'ip6tables']) {
    if (!rulesHold(root(tool, ['-w', '-S']).stdout, uid())) stop(`the runner's ${tool} rules for ${WALK_USER} are not in place. Nothing may start.`);
  }
  const {real} = JSON.parse(readFileSync(join(work, 'outside.json'), 'utf8'));
  const inside = asWalkUser(process.execPath, ['-e', TRY, ...PUBLIC, ...real.map(host => `${host}:443`)], {allowFailure: true, timeout: 90_000, cwd: '/'});
  const said = inside.stdout.trim();
  if (inside.status !== 0) stop(`the walk's account is not closed off from the internet. Nothing may start. ${said || inside.stderr.trim()}`);
  console.log(`runner: ${WALK_USER} reaches nothing outside (${said})`);
  if (!proxy) return;
  const state = JSON.parse(readFileSync(join(work, 'state.json'), 'utf8'));
  return client(state)('/__walk').then(answer => {
    if (answer.json?.walk !== state.nonce) stop(`the proxy on this runner did not answer with this run's code (${answer.status})`);
    console.log('runner: the server name\'s proxy answers with this run\'s code');
  }, error => stop(`the proxy on this runner does not answer: ${error.message}`));
}

if (import.meta.url === `file://${process.argv[1]}`) await main(async () => {
  const work = resolve(option('work', 'build/signed-in'));
  const command = process.argv[2];
  if (command === 'close') { await close(work); await prove(work, {proxy: false}); }
  else if (command === 'prove') await prove(work);
  else if (command === 'open') open();
  else stop('usage: runner.mjs close|prove|open --work <folder>');
});
