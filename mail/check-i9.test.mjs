import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { copyFileSync, cpSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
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
