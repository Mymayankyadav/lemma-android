// The disposable local stack of the signed-in walk: core's own database, sign-in, storage and functions in Docker.
//   node walk/signed-in/stack.mjs up --core <core checkout> --work <folder>
//   node walk/signed-in/stack.mjs down --work <folder>
// "up" closes the containers' network first (core's migrations schedule jobs that post to the real project), proves it is
// closed, and only then starts the database. Everything it makes lives in Docker and in <folder>; "down" removes it.
import {randomBytes, randomUUID} from 'node:crypto';
import {cpSync, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {makeCertificates} from './certs.mjs';
import {API_PORT, BRIDGE, CORE_HOST, CORE_ORIGIN, DB_PORT, MAIL_PORT, NETWORK, PROJECT, PROXY_PORT, SUBNET, main, option, output, root, run, stop} from './lib.mjs';

/** Services the app does not need here. Realtime only wakes the phone early; without it the app polls. */
export const EXCLUDED = ['studio', 'imgproxy', 'logflare', 'vector', 'supavisor', 'postgres-meta', 'realtime'];
export const SINK = `${PROJECT}-sink`;
/** Functions the deploy publishes with --no-verify-jwt (core's supabase.yml): their handlers check the caller. */
export const OPEN_FUNCTIONS = ['mcp', 'account-delete', 'push', 'capture', 'embed', 'life-sync', 'reader-import'];

/** The stack's config: core's settings for a local stack, with the issuer the app and its native code expect. */
export function config(major, secret = randomBytes(32).toString('hex')) {
  return `# Written by walk/signed-in/stack.mjs for one run. The issuer and the mail links carry the app's server name, which
# only the walk's own proxy answers. api.external_url stays local: the Supabase CLI calls that address itself.
project_id = "${PROJECT}"
[api]
enabled = true
port = ${API_PORT}
schemas = ["public", "graphql_public"]
extra_search_path = ["public", "extensions"]
max_rows = 1000
[db]
port = ${DB_PORT}
major_version = ${major}
health_timeout = "5m"
[db.seed]
enabled = false
[studio]
enabled = false
[realtime]
# Its tables are part of core's migrations; the service itself is left out (EXCLUDED).
enabled = true
[analytics]
enabled = false
[inbucket]
enabled = true
port = ${MAIL_PORT}
[storage]
enabled = true
file_size_limit = "50MiB"
[auth]
enabled = true
site_url = "http://127.0.0.1:4173"
additional_redirect_urls = ["https://localhost/**", "http://127.0.0.1:*/**", "http://localhost:*/**",
  "io.github.mymayankyadav.lemma://auth/callback", "io.github.mymayankyadav.lemma.canary://auth/callback"]
external_url = "${CORE_ORIGIN}/auth/v1"
jwt_issuer = "${CORE_ORIGIN}/auth/v1"
# Long enough for a whole walk, whatever the emulator's clock says.
jwt_expiry = 604800
enable_signup = false
[auth.rate_limit]
email_sent = 1000
sign_in_sign_ups = 1000
token_refresh = 1000
token_verifications = 1000
[auth.email]
enable_signup = true
enable_confirmations = false
max_frequency = "1s"
[edge_runtime]
enabled = true
policy = "per_worker"
[edge_runtime.secrets]
LIFE_MCP_ENABLED = "true"
MONEY_MCP_ENABLED = "true"
LIFE_MCP_PUBLIC_SUPABASE_URL = "${CORE_ORIGIN}"
# Signs the short-lived address a file of a Drive task is sent to; made for this run.
PUSH_SHARED_SECRET = "${secret}"
${OPEN_FUNCTIONS.map(name => `[functions.${name}]\nverify_jwt = false`).join('\n')}
`;
}

const docker = (args, options) => run('docker', args, options);
const supabase = (work, args, options) => run(process.env.SUPABASE_CLI ?? 'supabase', ['--workdir', join(work, 'core'), ...args],
  {env: {...process.env, DO_NOT_TRACK: '1', SUPABASE_TELEMETRY_DISABLED: '1'}, stdio: ['ignore', 'pipe', 'pipe'], ...options});
const image = name => output('docker', ['images', '--format', '{{.Repository}}:{{.Tag}}']).split('\n').find(line => line.includes(`/${name}:`));

/** Close the containers' way out: their own bridge, no address translation, and a rule that rejects what leaves it. */
export function closeNetwork() {
  docker(['network', 'create', '--driver', 'bridge', '--subnet', SUBNET, '-o', `com.docker.network.bridge.name=${BRIDGE}`,
    '-o', 'com.docker.network.bridge.enable_ip_masquerade=false', NETWORK]);
  root('iptables', ['-I', 'DOCKER-USER', '-i', BRIDGE, '!', '-o', BRIDGE, '-j', 'REJECT']);
}

/** Prove it before anything of core's runs: the server's name means an empty container, and no address outside answers. */
export function proveClosed(postgresImage) {
  const rules = root('iptables', ['-S', 'DOCKER-USER']).stdout;
  if (!new RegExp(`-A DOCKER-USER -i ${BRIDGE} ! -o ${BRIDGE} -j REJECT`).test(rules)) {
    stop('The containers\' network is not closed (no reject rule in DOCKER-USER). Nothing was started.');
  }
  docker(['run', '-d', '--name', SINK, '--network', NETWORK, '--network-alias', CORE_HOST, '--entrypoint', 'sleep', postgresImage, 'infinity']);
  const inside = output('docker', ['inspect', '-f', `{{(index .NetworkSettings.Networks "${NETWORK}").IPAddress}}`, SINK]);
  const named = output('docker', ['exec', SINK, 'getent', 'hosts', CORE_HOST]).split(/\s+/)[0];
  if (named !== inside) stop(`Inside the stack ${CORE_HOST} means ${named || 'nothing'}, not the walk's own container (${inside}). Nothing was started.`);
  // A public address that is not ours to reach and not the project's: it must be refused, not merely slow.
  const out = docker(['exec', SINK, 'timeout', '5', 'bash', '-c', 'exec 3<>/dev/tcp/1.1.1.1/443'], {allowFailure: true});
  if (out.status === 0) stop('A container of the stack reached the internet. Nothing was started.');
}

/** Fetch the functions' packages into the volume the stack's function runtime reads, while a way out still exists. The
 *  bundler reads the code and downloads packages; it runs nothing of core's, and no database exists yet.
 *  WALK_CA_BUNDLE: only for a machine whose own network re-signs TLS (not a GitHub runner). */
export function fetchPackages(work, runtimeImage) {
  const volume = `supabase_edge_runtime_${PROJECT}`, core = join(work, 'core'), ca = process.env.WALK_CA_BUNDLE;
  docker(['volume', 'create', '--label', `com.supabase.cli.project=${PROJECT}`, volume]);
  // These containers download packages, so they have a way out, but not to the app's server: its name leads nowhere in them.
  const inside = (entrypoint, args) => output('docker', ['run', '--rm', '--network', 'host', '--add-host', `${CORE_HOST}:127.0.0.1`, '-v', `${volume}:/root/.cache/deno`,
    '-v', `${core}:${core}:ro`, ...(ca ? ['-e', 'DENO_TLS_CA_STORE=system', '-v', `${ca}:/etc/ssl/certs/ca-certificates.crt:ro`] : []),
    '--entrypoint', entrypoint, runtimeImage, ...args]);
  const named = inside('sh', ['-c', `getent ahosts ${CORE_HOST} | cut -d" " -f1 | sort -u`]);
  if (named !== '127.0.0.1') stop(`In the container that downloads packages ${CORE_HOST} means ${named || 'nothing'} and not this machine. Nothing was started.`);
  const bundle = file => inside('edge-runtime', ['bundle', '--entrypoint', file, '--output', '/tmp/walk.eszip', '--timeout', '200']);
  for (const name of OPEN_FUNCTIONS) bundle(join(core, 'supabase/functions', name, 'index.ts'));
  // The bundler leaves type packages out, but the runtime asks for them when a function starts: name them as code once.
  const types = inside('sh', ['-c', 'grep -rhoE "npm:[@a-z][^\\"\' );]*" /root/.cache/deno/remote | sort -u']).split('\n').filter(Boolean);
  const list = join(core, 'supabase/walk-types.ts');
  writeFileSync(list, ['npm:@types/node', ...types].map(name => `import ${JSON.stringify(name)};\n`).join(''));
  bundle(list);
}

/** Copy what the functions and migrations need out of the core checkout, with the walk's own config. */
export function prepare(core, work) {
  const from = resolve(core), to = join(work, 'core');
  const major = /^major_version = (\d+)$/m.exec(readFileSync(join(from, 'supabase/config.toml'), 'utf8'))?.[1];
  if (!major) stop(`${from}/supabase/config.toml names no PostgreSQL major_version`);
  rmSync(to, {recursive: true, force: true});
  mkdirSync(to, {recursive: true});
  for (const folder of ['supabase', 'contracts', 'src']) cpSync(join(from, folder), join(to, folder), {recursive: true});
  writeFileSync(join(to, 'supabase/config.toml'), config(major));
  return to;
}

export function up(core, work) {
  const started = Date.now();
  const times = {};
  const lap = name => { times[name] = Math.round((Date.now() - started) / 1000); console.log(`stack: ${name} (${times[name]} s)`); };
  mkdirSync(work, {recursive: true});
  down(work);
  prepare(core, work);
  const postgres = image('postgres') ?? pull(work, 'postgres');
  fetchPackages(work, image('edge-runtime') ?? pull(work, 'edge-runtime'));
  lap('the functions have their packages');
  closeNetwork();
  proveClosed(postgres);
  lap('the containers\' network is closed');
  const log = supabase(work, ['start', '--network-id', NETWORK, ...EXCLUDED.flatMap(name => ['-x', name])]);
  writeFileSync(join(work, 'supabase-start.log'), `${log.stdout}\n${log.stderr}`.replaceAll(/(key|secret|Secret|Key)(["\s:=|│]+)\S+/g, '$1$2…'));
  lap('the stack is up');
  const status = JSON.parse(supabase(work, ['status', '-o', 'json']).stdout.replace(/^[^{]*/, ''));
  const keys = {publishable: status.PUBLISHABLE_KEY ?? status.ANON_KEY, service: status.SECRET_KEY ?? status.SERVICE_ROLE_KEY};
  if (!keys.publishable || !keys.service) stop('supabase status gave no keys for the local stack');
  const state = {nonce: randomUUID(), keys, tls: makeCertificates(work), port: Number(option('port', PROXY_PORT)), times};
  writeFileSync(join(work, 'state.json'), JSON.stringify(state, null, 1), {mode: 0o600});
  return state;
}

function pull(work, service) {
  const version = JSON.parse(supabase(work, ['services', '-o', 'json']).stdout);
  const list = version.services ?? version;
  const name = `public.ecr.aws/supabase/${service}:${list.find(item => item.name.endsWith(`/${service}`)).local}`;
  docker(['pull', '-q', name]);
  return name;
}

export function down(work) {
  if (existsSync(join(work, 'core/supabase/config.toml'))) supabase(work, ['stop', '--no-backup'], {allowFailure: true});
  docker(['rm', '-f', SINK], {allowFailure: true});
  root('iptables', ['-D', 'DOCKER-USER', '-i', BRIDGE, '!', '-o', BRIDGE, '-j', 'REJECT'], {allowFailure: true});
  docker(['network', 'rm', NETWORK], {allowFailure: true});
  rmSync(join(work, 'state.json'), {force: true});
}

if (import.meta.url === `file://${process.argv[1]}`) await main(async () => {
  const work = resolve(option('work', 'build/signed-in'));
  if (process.argv[2] === 'up') up(option('core') ?? stop('name the core checkout with --core'), work);
  else if (process.argv[2] === 'down') down(work);
  else stop('usage: stack.mjs up --core <checkout> --work <folder> | down --work <folder>');
});
