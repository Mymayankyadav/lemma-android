// The signed-in walk's front door: HTTPS for the app's own server name, answered by the disposable local stack.
//   node walk/signed-in/proxy.mjs --state <state.json>
// It forwards to 127.0.0.1 only. It has no other upstream, so nothing the app sends can leave the runner through it.
// The app's build carries the public key of the real project; the local stack has its own, made on this run, so the
// proxy swaps that one value. Everything else passes unchanged. "Continue with Google" is the one step it stands in
// for: it asks the local stack for a sign-in link for the made-up person (the same PKCE exchange the app started) and
// follows the link from the local mailbox, so the app gets its code from the stack's own sign-in service.
import {createServer} from 'node:https';
import {request} from 'node:http';
import {connect} from 'node:net';
import {readFileSync, writeFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {API_PORT, CORE_HOST, CORE_ORIGIN, MAIL_PORT, PERSON, PROXY_PORT, option} from './lib.mjs';

/** The request headers for the local stack: its own public key instead of the one the app was built with. */
export function localHeaders(headers, keys, host = `127.0.0.1:${API_PORT}`) {
  const next = {...headers, host, 'x-forwarded-proto': 'https', 'x-forwarded-host': CORE_HOST, 'x-forwarded-port': '443'};
  const sent = headers.apikey;
  if (sent !== undefined) next.apikey = keys.publishable;
  // supabase-js sends the public key as the bearer until someone is signed in.
  const bearer = /^Bearer (.+)$/i.exec(headers.authorization ?? '')?.[1];
  if (bearer && (bearer === sent || /^sb_publishable_/.test(bearer))) next.authorization = `Bearer ${keys.publishable}`;
  delete next.connection;
  return next;
}

/** The path for the local stack: a public key in the query (web sockets) is swapped like the header. */
export function localPath(path, keys) {
  const url = new URL(path, CORE_ORIGIN);
  if (url.searchParams.has('apikey')) url.searchParams.set('apikey', keys.publishable);
  return url.pathname + url.search;
}

/** The parts of the app's own Google sign-in request the stand-in needs, or why it cannot be used. */
export function signInRequest(path) {
  const url = new URL(path, CORE_ORIGIN);
  if (url.pathname !== '/auth/v1/authorize') return null;
  const p = url.searchParams;
  if (p.get('provider') !== 'google') return {error: `unexpected provider "${p.get('provider')}"`};
  if (!p.get('code_challenge') || !p.get('redirect_to')) return {error: 'no PKCE challenge or return address'};
  return {challenge: p.get('code_challenge'), method: p.get('code_challenge_method') ?? 'plain', redirect: p.get('redirect_to')};
}

/** The sign-in link in the local mail's text or HTML. */
export function linkIn(mail) {
  const text = `${mail.Text ?? ''}\n${mail.HTML ?? ''}`.replaceAll('&amp;', '&');
  return new RegExp(`${CORE_ORIGIN.replaceAll('.', '\\.')}/auth/v1/verify\\?[^\\s"'<>)]+`).exec(text)?.[0] ?? null;
}

async function local(url, options = {}) {
  const response = await fetch(url, {redirect: 'manual', ...options});
  return response;
}

/** Sign the made-up person in for the app's PKCE request; returns the link that hands the app its code. */
export async function signInLink(asked, keys) {
  const mail = `http://127.0.0.1:${MAIL_PORT}/api/v1`;
  const sent = Date.now();
  const response = await local(`http://127.0.0.1:${API_PORT}/auth/v1/otp?redirect_to=${encodeURIComponent(asked.redirect)}`, {
    method: 'POST', headers: {'content-type': 'application/json', apikey: keys.publishable},
    body: JSON.stringify({email: PERSON.email, create_user: false, code_challenge: asked.challenge, code_challenge_method: asked.method}),
  });
  if (!response.ok) throw new Error(`the local sign-in service answered ${response.status}: ${(await response.text()).slice(0, 200)}`);
  for (let attempt = 0; attempt < 40; attempt += 1) {
    const list = await (await local(`${mail}/search?query=${encodeURIComponent(`to:${PERSON.email}`)}&limit=5`)).json();
    const newest = (list.messages ?? []).find(item => Date.parse(item.Created) >= sent - 2_000);
    if (newest) {
      const link = linkIn(await (await local(`${mail}/message/${newest.ID}`)).json());
      if (link) return link;
    }
    await delay(250);
  }
  throw new Error('no sign-in mail reached the local mailbox within 10 s');
}

/** The address that hands the app its code, when an answer to the sign-in link leads there; else null. */
export const appCallback = (path, location) => path === '/auth/v1/verify' && /^io\.github\.mymayankyadav\.lemma(\.canary)?:\/\/auth\/callback\?/.test(location ?? '')
  ? location : null;

export function start(state, log = line => process.stdout.write(`${JSON.stringify(line)}\n`), onCallback = () => undefined) {
  const {keys, nonce, tls} = state;
  const server = createServer({cert: readFileSync(tls.cert), key: readFileSync(tls.key)}, async (req, res) => {
    const started = Date.now();
    const path = (req.url ?? '/').split('?')[0];
    const done = (status, extra = {}) => log({at: new Date().toISOString(), method: req.method, path, status, ms: Date.now() - started, ...extra});
    if (path === '/__walk') {
      res.writeHead(200, {'content-type': 'application/json', 'cache-control': 'no-store', 'access-control-allow-origin': '*'});
      res.end(JSON.stringify({walk: nonce}));
      done(200);
      return;
    }
    const asked = req.method === 'GET' ? signInRequest(req.url) : null;
    if (asked) {
      try {
        if (asked.error) throw new Error(asked.error);
        res.writeHead(302, {location: await signInLink(asked, keys), 'cache-control': 'no-store'});
        res.end();
        done(302, {signIn: PERSON.email});
      } catch (error) {
        res.writeHead(502, {'content-type': 'text/plain'});
        res.end(`The walk's sign-in did not work: ${error.message}`);
        done(502, {error: error.message});
      }
      return;
    }
    const upstream = request({host: '127.0.0.1', port: API_PORT, method: req.method, path: localPath(req.url, keys),
      headers: localHeaders(req.headers, keys)}, answer => {
      const callback = appCallback(path, answer.headers.location);
      if (callback) onCallback(callback);
      res.writeHead(answer.statusCode, answer.headers);
      answer.pipe(res);
      answer.on('end', () => done(answer.statusCode));
    });
    upstream.on('error', error => {
      if (!res.headersSent) res.writeHead(502, {'content-type': 'text/plain'});
      res.end(`The local stack did not answer: ${error.message}`);
      done(502, {error: error.message});
    });
    req.pipe(upstream);
  });
  // Web sockets (realtime): the same swap, then a plain pipe.
  server.on('upgrade', (req, socket, head) => {
    const upstream = connect(API_PORT, '127.0.0.1', () => {
      const headers = localHeaders(req.headers, keys);
      upstream.write(`GET ${localPath(req.url, keys)} HTTP/1.1\r\n${Object.entries({...headers, connection: 'Upgrade'})
        .map(([name, value]) => `${name}: ${value}`).join('\r\n')}\r\n\r\n`);
      if (head.length) upstream.write(head);
      upstream.pipe(socket).pipe(upstream);
    });
    upstream.on('error', () => socket.destroy());
    socket.on('error', () => upstream.destroy());
    log({at: new Date().toISOString(), method: 'UPGRADE', path: (req.url ?? '').split('?')[0]});
  });
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(state.port ?? PROXY_PORT, '127.0.0.1', () => { log({ready: true, port: server.address().port}); resolve(server); });
  });
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const file = option('state');
  // An emulator image without a full browser cannot hand the address on; walk.mjs then sends it to the app itself.
  await start(JSON.parse(readFileSync(file, 'utf8')), undefined,
    address => writeFileSync(join(dirname(file), 'callback.json'), JSON.stringify({address, at: Date.now()}), {mode: 0o600}));
}
