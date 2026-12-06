import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { copyFileSync, cpSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const moduleDir = fileURLToPath(new URL('.', import.meta.url));

function run(moduleRoot) {
  const result = spawnSync(process.execPath, [join(moduleRoot, 'check-i9.mjs')], { encoding: 'utf8' });
  assert.ifError(result.error);
  return result;
}

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'lemma-mail-i9-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const mail = join(root, 'mail');
  mkdirSync(mail);
  copyFileSync(join(moduleDir, 'check-i9.mjs'), join(mail, 'check-i9.mjs'));
  cpSync(join(moduleDir, 'src', 'main'), join(mail, 'src', 'main'), { recursive: true });
  for (const dir of ['android/app/src/main', 'beta/host/src/main', 'beta/web', 'health/src/main', 'usage/src/main']) {
    mkdirSync(join(root, dir), { recursive: true });
  }
  return { mail, root };
}

test('I9 mail source boundary passes on the checkout', () => {
  const result = run(moduleDir);
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /I9 mail source boundary passed/);
});

test('I9 rejects password access outside the approved IMAP authentication call', t => {
  for (const extra of [
    'System.out.println(credential.password);',
    'System.err.print(credential.password);',
    'char[] unexpectedCopy = credential.password;',
  ]) {
    const { mail } = fixture(t);
    const source = join(mail, 'src/main/java/io/github/mymayankyadav/lemma/mail/ImapReadClient.java');
    const original = readFileSync(source, 'utf8');
    const changed = original.replace('            store.connect(', `            ${extra}\n            store.connect(`);
    assert.notEqual(changed, original);
    writeFileSync(source, changed);
    const invalid = run(mail);
    assert.notEqual(invalid.status, 0);
    assert.match(invalid.stderr, /Unexpected credential logging surface|Only the IMAP connect call should materialize/);
  }
});

test('I9 rejects console and logger sinks throughout the native credential boundary', t => {
  for (const name of ['ImscMailActivity', 'MailCredential', 'MailVault', 'ImapReadClient', 'MailIndexSync']) {
    for (const logging of [
      'System . out . println("synthetic marker");',
      'java.util.logging.Logger.getAnonymousLogger().info("synthetic marker");',
      'new java.io.PrintWriter(System.err).println("synthetic marker");',
    ]) {
      const { mail } = fixture(t);
      const source = join(mail, `src/main/java/io/github/mymayankyadav/lemma/mail/${name}.java`);
      const original = readFileSync(source, 'utf8');
      const close = original.lastIndexOf('}');
      assert.ok(close > 0);
      writeFileSync(source, `${original.slice(0, close)}static { ${logging} }\n${original.slice(close)}`);
      const invalid = run(mail);
      assert.notEqual(invalid.status, 0);
      assert.match(invalid.stderr, /Unexpected credential logging surface/);
    }
  }
});

test('I9 rejects enabling protocol or authentication debug output', t => {
  for (const setting of ['mail.debug', 'mail.debug.auth']) {
    const { mail } = fixture(t);
    const source = join(mail, 'src/main/java/io/github/mymayankyadav/lemma/mail/ImapReadClient.java');
    const original = readFileSync(source, 'utf8');
    const changed = original.replace(`settings.setProperty("${setting}", "false");`,
      `settings.setProperty("${setting}", "true");`);
    assert.notEqual(changed, original);
    writeFileSync(source, changed);
    const invalid = run(mail);
    assert.notEqual(invalid.status, 0);
    assert.match(invalid.stderr, /IMAP protocol and authentication debug must remain disabled/);
  }
});

test('I9 rejects exporting the credential type with or without a final modifier', t => {
  for (const declaration of ['public class MailCredential', 'public final class MailCredential']) {
    const { mail } = fixture(t);
    const source = join(mail, 'src/main/java/io/github/mymayankyadav/lemma/mail/MailCredential.java');
    const original = readFileSync(source, 'utf8');
    const changed = original.replace('final class MailCredential', declaration);
    assert.notEqual(changed, original);
    writeFileSync(source, changed);
    const invalid = run(mail);
    assert.notEqual(invalid.status, 0);
    assert.match(invalid.stderr, /The IMAP credential type must remain package-private/);
  }
});

test('I9 rejects credential storage references in the native Life bridge', t => {
  const { mail, root } = fixture(t);
  const source = join(root, 'bridge/native/src/main/java/example/LifeBridgePlugin.java');
  mkdirSync(dirname(source), { recursive: true });
  writeFileSync(source, 'package example;\nclass LifeBridgePlugin {}\n');
  const clean = run(mail);
  assert.equal(clean.status, 0, clean.stderr);

  writeFileSync(source, 'package example;\nimport io.github.mymayankyadav.lemma.mail.AndroidMailKey;\n');
  const invalid = run(mail);
  assert.notEqual(invalid.status, 0);
  assert.match(invalid.stderr, /IMSc credential storage or retrieval reference outside mail.*LifeBridgePlugin\.java/);
});

test('I9 rejects the Keystore alias in the Life web bridge', t => {
  const { mail, root } = fixture(t);
  const source = join(root, 'bridge/web/port.ts');
  mkdirSync(dirname(source), { recursive: true });
  writeFileSync(source, "export const method = 'mailImapConnect';\n");
  const clean = run(mail);
  assert.equal(clean.status, 0, clean.stderr);

  writeFileSync(source, "export const alias = 'lemma.imsc.mail.v1';\n");
  const invalid = run(mail);
  assert.notEqual(invalid.status, 0);
  assert.match(invalid.stderr, /IMSc credential storage or retrieval reference outside mail.*port\.ts/);
});

test('I9 rejects credential access in the Canary Android flavor', t => {
  const { mail, root } = fixture(t);
  const source = join(root, 'android/app/src/canary/java/example/CanaryPhoneData.java');
  mkdirSync(dirname(source), { recursive: true });
  writeFileSync(source, 'package example;\nimport io.github.mymayankyadav.lemma.mail.MailHost;\n');
  const clean = run(mail);
  assert.equal(clean.status, 0, clean.stderr);

  writeFileSync(source, 'package example;\nimport io.github.mymayankyadav.lemma.mail.MailVault;\n');
  const invalid = run(mail);
  assert.notEqual(invalid.status, 0);
  assert.match(invalid.stderr, /IMSc credential storage or retrieval reference outside mail.*CanaryPhoneData\.java/);
});

test('I9 rejects the Keystore alias in shared Canary bridge assets', t => {
  const { mail, root } = fixture(t);
  const source = join(root, 'android/app/src/community/assets/public/lemma-bridge-compatibility.js');
  mkdirSync(dirname(source), { recursive: true });
  writeFileSync(source, 'window.LemmaBridgeCompatibility = { version: 3 };\n');
  const clean = run(mail);
  assert.equal(clean.status, 0, clean.stderr);

  writeFileSync(source, "window.LemmaBridgeCompatibility = { alias: 'lemma.imsc.mail.v1' };\n");
  const invalid = run(mail);
  assert.notEqual(invalid.status, 0);
  assert.match(invalid.stderr, /IMSc credential storage or retrieval reference outside mail.*lemma-bridge-compatibility\.js/);
});

test('I2 rejects missing dialog protection even when the activity is secure', t => {
  const { mail } = fixture(t);
  const source = join(mail, 'src/main/java/io/github/mymayankyadav/lemma/mail/ImscMailActivity.java');
  const original = readFileSync(source, 'utf8');
  assert.match(original, /getWindow\(\)\.addFlags\(WindowManager\.LayoutParams\.FLAG_SECURE\)/);
  const changed = original.replace('dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);', '');
  assert.notEqual(changed, original);
  writeFileSync(source, changed);
  const invalid = run(mail);
  assert.notEqual(invalid.status, 0);
  assert.match(invalid.stderr, /Every native mail dialog must set FLAG_SECURE before display/);
});

test('I2 rejects securing a dialog only after it has been displayed', t => {
  const { mail } = fixture(t);
  const source = join(mail, 'src/main/java/io/github/mymayankyadav/lemma/mail/ImscMailActivity.java');
  const original = readFileSync(source, 'utf8');
  const changed = original.replace(
    /dialog\.getWindow\(\)\.addFlags\(WindowManager\.LayoutParams\.FLAG_SECURE\);\s*dialog\.show\(\);/,
    'dialog.show();\n        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);');
  assert.notEqual(changed, original);
  writeFileSync(source, changed);
  const invalid = run(mail);
  assert.notEqual(invalid.status, 0);
  assert.match(invalid.stderr, /Every native mail dialog must set FLAG_SECURE before display/);
});

test('I2 rejects bypassing protection for each of the three private dialogs', t => {
  for (let bypass = 0; bypass < 3; bypass++) {
    const { mail } = fixture(t);
    const source = join(mail, 'src/main/java/io/github/mymayankyadav/lemma/mail/ImscMailActivity.java');
    const original = readFileSync(source, 'utf8');
    let index = 0;
    const changed = original.replace(/showSecure\((dialog|preview)\);/g, (match, dialog) =>
      index++ === bypass ? `${dialog}.show();` : match);
    assert.equal(index, 3);
    assert.notEqual(changed, original);
    writeFileSync(source, changed);
    const invalid = run(mail);
    assert.notEqual(invalid.status, 0);
    assert.match(invalid.stderr, /Native mail dialog display must use the secure window helper/);
  }
});
