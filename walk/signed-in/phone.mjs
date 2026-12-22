// A stand-in phone for checking the stack without an emulator: it signs in through the app's own sign-in request, enrols a
// device key made on this run and sends the signed capability report the native code sends. The emulator does the same
// steps itself; "walk/signed-in/check.mjs" uses these to say which step is broken before the emulator starts.
import {createHash, generateKeyPairSync, randomBytes, randomUUID, sign} from 'node:crypto';
import {request} from 'node:https';
import {readFileSync} from 'node:fs';
import {CORE_HOST, CORE_ORIGIN, PERSON, stop} from './lib.mjs';

/** HTTPS to the app's server name, which here can only mean the walk's proxy: fixed address, only this run's authority. */
export function client(state) {
  const ca = readFileSync(state.tls.ca);
  return (path, {method = 'GET', headers = {}, body} = {}) => new Promise((resolve, reject) => {
    const text = body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body);
    const call = request({host: '127.0.0.1', port: state.port, servername: CORE_HOST, ca, method, path,
      headers: {host: CORE_HOST, ...(text === undefined ? {} : {'content-type': 'application/json', 'content-length': Buffer.byteLength(text)}), ...headers}}, answer => {
      let data = '';
      answer.setEncoding('utf8').on('data', part => { data += part; }).on('end', () => {
        let json; try { json = JSON.parse(data); } catch { /* not JSON */ }
        resolve({status: answer.statusCode, headers: answer.headers, text: data, json});
      });
    });
    call.on('error', reject);
    call.end(text);
  });
}

/** "Continue with Google" as the app starts it (PKCE), up to the session the app would keep. */
export async function signIn(call, key, redirect = 'io.github.mymayankyadav.lemma://auth/callback') {
  const verifier = randomBytes(48).toString('base64url');
  const challenge = createHash('sha256').update(verifier).digest('base64url');
  const query = new URLSearchParams({provider: 'google', redirect_to: redirect, code_challenge: challenge, code_challenge_method: 's256'});
  let next = `/auth/v1/authorize?${query}`;
  for (let hop = 0; hop < 4; hop += 1) {
    const answer = await call(next);
    const to = answer.headers.location;
    if (!to) stop(`sign-in: ${next.split('?')[0]} answered ${answer.status} and no redirect: ${answer.text.slice(0, 200)}`);
    if (to.startsWith(redirect)) {
      const code = new URL(to).searchParams.get('code');
      if (!code) stop(`sign-in: the app's address came back without a code: ${to.slice(0, 200)}`);
      const session = await call('/auth/v1/token?grant_type=pkce', {method: 'POST', headers: {apikey: key}, body: {auth_code: code, code_verifier: verifier}});
      if (session.status !== 200) stop(`sign-in: the code was not accepted (${session.status}): ${session.text.slice(0, 200)}`);
      return session.json;
    }
    const url = new URL(to, CORE_ORIGIN);
    if (url.origin !== CORE_ORIGIN) stop(`sign-in: a redirect left the app's server name: ${url.origin}`);
    next = url.pathname + url.search;
  }
  return stop('sign-in: too many redirects');
}

const claims = token => JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString());
/** What the native code checks in the token before it uses it (gateway CoreAccess). */
export function nativeAccepts(token) {
  const c = claims(token);
  return c.iss === `${CORE_ORIGIN}/auth/v1` && c.aud === 'authenticated' && c.role === 'authenticated' && c.sub === PERSON.id
    && c.is_anonymous === false && c.client_id === undefined && typeof c.session_id === 'string';
}

export async function rpc(call, key, token, name, body) {
  const answer = await call(`/rest/v1/rpc/${name}`, {method: 'POST', headers: {apikey: key, authorization: `Bearer ${token}`}, body});
  if (answer.status !== 200) stop(`${name} answered ${answer.status}: ${answer.text.slice(0, 300)}`);
  return answer.json;
}

/** The device key the native code would keep in the Android Keystore; here it lives in memory for one run. */
export async function enrol(call, key, token) {
  const {privateKey, publicKey} = generateKeyPairSync('ec', {namedCurve: 'P-256'});
  // The registered form: the compressed P-256 point, as the native code writes it.
  const {x, y} = publicKey.export({format: 'jwk'});
  const point = Buffer.concat([Buffer.from([Buffer.from(y, 'base64url').at(-1) & 1 ? 3 : 2]), Buffer.from(x, 'base64url')]);
  const device = await rpc(call, key, token, 'register_app_device', {p_key: randomUUID(), p_label: 'Walk phone', p_platform: 'android'});
  const id = device.id ?? device;
  const registered = await rpc(call, key, token, 'life_register_device_key', {p_device_id: id, p_purpose: 'device',
    p_public_key: `p256v1:${point.toString('base64url')}`});
  return {id, privateKey, registered};
}

/** core's deviceStatementFrame (supabase/functions/mcp/life-device-signature.ts), which the native code also builds. */
export function statementFrame(domain, owner, device, request, digest) {
  const uuid = value => Buffer.from(value.replaceAll('-', ''), 'hex');
  const body = Buffer.concat([Buffer.from(domain), uuid(owner), uuid(device), uuid(request), Buffer.from([0]), digest]);
  const length = Buffer.alloc(4);
  length.writeUInt32BE(body.length);
  return Buffer.concat([Buffer.from('lemma.a5.local\0'), Buffer.from([1, 1]), length, body]);
}

/** The signed capability report; the server answers whether Drive tasks are on for this phone. */
export async function reportCapabilities(call, key, token, phone) {
  const request_id = randomUUID();
  const json = JSON.stringify({device_id: phone.id, request_id, reported_at: new Date().toISOString(), capabilities: ['drive_task_v1', 'tab_profiles_v1']});
  const frame = statementFrame('lemma.device-capabilities.v1\0', PERSON.id, phone.id, request_id, createHash('sha256').update(json).digest());
  return call('/functions/v1/mcp/life/device-result', {method: 'POST', headers: {apikey: key, authorization: `Bearer ${token}`},
    body: {capabilities_json: json, signature_der_base64: sign('sha256', frame, phone.privateKey).toString('base64')}});
}

/** One signed Drive statement from the phone, as its Drive screens send it ("status" is what they draw from). */
export async function drive(call, key, token, phone, task, op, args = {}) {
  const statement_id = randomUUID();
  const domain = 'lemma.drive-device.v1';
  const json = JSON.stringify({device_id: phone.id, statement_id, task, op, args, expires_at: new Date(Date.now() + 120_000).toISOString()});
  const frame = statementFrame(`${domain}\0`, PERSON.id, phone.id, statement_id, createHash('sha256').update(json).digest());
  const answer = await call('/functions/v1/mcp/life/device-result', {method: 'POST', headers: {apikey: key, authorization: `Bearer ${token}`},
    body: {drive_json: json, signature_der_base64: sign('sha256', frame, phone.privateKey).toString('base64')}});
  if (answer.status !== 200) stop(`the phone's Drive "${op}" was answered ${answer.status}`);
  return answer.json.value;
}
