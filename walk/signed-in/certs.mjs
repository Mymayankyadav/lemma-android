// A certificate authority for one run, and the one certificate it signs: the app's server name. The authority can sign
// nothing else (name constraint), lives two days, and its key is deleted as soon as that certificate exists.
//   node walk/signed-in/certs.mjs --work <folder>
import {createHash, X509Certificate} from 'node:crypto';
import {mkdirSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {CORE_HOST, output, run, stop} from './lib.mjs';

const config = folder => `[req]
distinguished_name = none
prompt = no
[none]
CN = ${CORE_HOST}
[ca]
default_ca = walk
[walk]
database = ${folder}/index.txt
new_certs_dir = ${folder}
rand_serial = yes
unique_subject = no
default_md = sha256
policy = any
email_in_dn = no
[any]
commonName = supplied
[authority]
basicConstraints = critical,CA:TRUE,pathlen:0
keyUsage = critical,keyCertSign
subjectKeyIdentifier = hash
nameConstraints = critical,permitted;DNS:${CORE_HOST}
[server]
basicConstraints = critical,CA:FALSE
keyUsage = critical,digitalSignature
extendedKeyUsage = serverAuth
subjectAltName = DNS:${CORE_HOST}
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
`;

/** Make the authority and the certificate. Dated a day back, so an emulator clock that runs behind still accepts them. */
export function makeCertificates(work) {
  const folder = join(work, 'tls'), at = name => join(folder, name);
  rmSync(folder, {recursive: true, force: true});
  mkdirSync(folder, {recursive: true, mode: 0o700});
  writeFileSync(at('walk.cnf'), config(folder));
  writeFileSync(at('index.txt'), '');
  const openssl = args => run('openssl', args);
  const day = offset => new Date(Date.now() + offset * 86_400_000).toISOString().replace(/[-:T]/g, '').slice(0, 14) + 'Z';
  // "openssl ca" and not "x509": the runner's OpenSSL 3.0 can only choose the start date there.
  const sign = (name, subject, section, authority) => {
    openssl(['genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:P-256', '-out', at(`${name}.key`)]);
    openssl(['req', '-new', '-config', at('walk.cnf'), '-subj', subject, '-key', at(`${name}.key`), '-out', at(`${name}.csr`)]);
    openssl(['ca', '-batch', '-notext', '-config', at('walk.cnf'), '-extensions', section, '-in', at(`${name}.csr`), '-out', at(`${name}.pem`),
      '-startdate', day(-1), '-enddate', day(2), ...authority]);
  };
  sign('ca', '/CN=Lemma signed-in walk (one run)', 'authority', ['-selfsign', '-keyfile', at('ca.key')]);
  sign('leaf', `/CN=${CORE_HOST}`, 'server', ['-cert', at('ca.pem'), '-keyfile', at('ca.key')]);
  rmSync(at('ca.key'));
  const ca = new X509Certificate(readFileSync(at('ca.pem'))), leaf = new X509Certificate(readFileSync(at('leaf.pem')));
  if (!leaf.verify(ca.publicKey) || leaf.checkHost(CORE_HOST) !== CORE_HOST) stop('The walk\'s certificate does not match its authority');
  return {
    ca: at('ca.pem'), cert: at('leaf.pem'), key: at('leaf.key'),
    /** The file name Android's trust store looks up. */
    androidName: `${output('openssl', ['x509', '-in', at('ca.pem'), '-noout', '-subject_hash_old'])}.0`,
    /** The key's fingerprint, for a desktop Chromium that should accept this certificate and no other. */
    spki: createHash('sha256').update(leaf.publicKey.export({type: 'spki', format: 'der'})).digest('base64'),
  };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  try { console.log(JSON.stringify(makeCertificates(resolve(process.argv[process.argv.indexOf('--work') + 1])), null, 1)); }
  catch (error) { console.error(`signed-in walk: ${error.message}`); process.exit(1); }
}
