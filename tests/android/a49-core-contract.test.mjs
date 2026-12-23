import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {existsSync, mkdtempSync, readFileSync, readdirSync, rmSync} from 'node:fs';
import {homedir, tmpdir} from 'node:os';
import {join, resolve} from 'node:path';
import test from 'node:test';
import ts from 'typescript';

const root = resolve(import.meta.dirname, '../..');
const core = process.env.A49_CORE_CHECKOUT;
assert(core, 'Set A49_CORE_CHECKOUT to the OS-F12 checkout containing docs/current/OS-L94.md.');
const document = readFileSync(join(core, 'docs/current/OS-L94.md'), 'utf8');
const bridge = readFileSync(join(core, 'src/platform/bridge.ts'), 'utf8');
const fixture = document.match(/\x60{3}ts\n([\s\S]*?)\n\x60{3}/)?.[1];
assert(fixture, 'OS-L94 must publish the typed Android fixture.');

// Read literal fixture data, never execute a source file fetched from a different checkout.
function readExample(source) {
  const constants = new Map();
  function value(node) {
    if (ts.isSatisfiesExpression(node)) return value(node.expression);
    if (ts.isStringLiteral(node)) return node.text;
    if (ts.isNumericLiteral(node)) return Number(node.text);
    if (node.kind === ts.SyntaxKind.TrueKeyword) return true;
    if (ts.isIdentifier(node)) {
      assert(constants.has(node.text));
      return constants.get(node.text);
    }
    if (ts.isPropertyAccessExpression(node)) return value(node.expression)[node.name.text];
    if (ts.isArrayLiteralExpression(node)) return node.elements.map(value);
    if (ts.isObjectLiteralExpression(node)) {
      const out = {};
      for (const field of node.properties) {
        if (ts.isSpreadAssignment(field)) Object.assign(out, value(field.expression));
        else {
          assert(ts.isPropertyAssignment(field));
          out[field.name.text] = value(field.initializer);
        }
      }
      return out;
    }
    throw new Error('Unsupported expression in Android fixture');
  }
  const file = ts.createSourceFile('fixture.ts', source, ts.ScriptTarget.Latest, true);
  for (const statement of file.statements) {
    if (!ts.isVariableStatement(statement)) continue;
    for (const decl of statement.declarationList.declarations) constants.set(decl.name.text, value(decl.initializer));
  }
  return Object.fromEntries(constants);
}

function jsonJar() {
  const cache = join(process.env.GRADLE_USER_HOME || join(homedir(), '.gradle'),
    'caches/modules-2/files-2.1/org.json/json/20240303');
  const jar = process.env.A49_JSON_JAR || readdirSync(cache).map(dir => join(cache, dir, 'json-20240303.jar')).find(existsSync);
  assert(jar, 'Resolve the existing Android unit test dependencies first.');
  const sha = createHash('sha256').update(readFileSync(jar)).digest('hex');
  const metadata = readFileSync(join(root, 'android/gradle/verification-metadata.xml'), 'utf8');
  assert(metadata.includes('sha256 value="' + sha + '"'), 'Unverified JSON library');
  return jar;
}

test('Android descriptors, picker, one-use read and acknowledgments agree with the OS-L94 fixture', () => {
  const example = readExample(fixture);
  const classes = mkdtempSync(join(tmpdir(), 'a49-contract-'));
  try {
    const jar = jsonJar();
    execFileSync('javac', ['-cp', jar, '-d', classes,
      join(root, 'android/app/src/main/java/io/github/mymayankyadav/lemma/bridge/ShareFilePolicy.java'),
      join(root, 'android/app/src/main/java/io/github/mymayankyadav/lemma/bridge/ShareIntakeAdapter.java'),
      join(import.meta.dirname, 'java/A49Fixture.java')]);
    const actual = JSON.parse(execFileSync('java', ['-cp', classes + ':' + jar, 'A49Fixture'],
      {input: JSON.stringify(example), encoding: 'utf8'}));
    assert.deepEqual(actual.result, example.result);
    assert.equal(actual.overflow.droppedCount, 2);
    assert.equal(actual.denied.reason, 'unreadable');
    assert.equal(actual.denied.source, 'picker');
    assert.equal(actual.expired.accessState, 'expired');
    assert.equal(Object.hasOwn(actual.expired, 'reason'), false);
    assert.match(bridge, /droppedCount\?: number/);
    assert.match(bridge, /reason\?: 'too_large' \| 'unsupported_type' \| 'unreadable'/);
    assert.equal(actual.incoming, true);
    assert.equal(actual.picker, true);
    assert.equal(actual.owner, true);
    assert.deepEqual(actual.ack, [example.item.references[0].transientRef]);
    assert.equal(actual.endpoint, 'https://localhost/_lemma/selection');
    assert.equal(actual.header, 'X-Lemma-Attachment');
    assert(document.includes(actual.endpoint) && document.includes(actual.header));
    for (const key of Object.keys(example.item.references[0])) assert(bridge.includes(key + ':'));
    assert.match(bridge, /references\?: SharedReference\[\]/);
    assert.match(bridge, /'consumed' \| 'discarded'/);
  } finally {
    rmSync(classes, {recursive: true, force: true});
  }
});

test('the share sheet goes through LemmaEntrance without broad storage access', () => {
  const manifest = readFileSync(join(root, 'android/app/src/main/AndroidManifest.xml'), 'utf8');
  assert.doesNotMatch(manifest, /android\.permission\.(?:READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE|MANAGE_EXTERNAL_STORAGE|READ_MEDIA_)/);
  const handlers = [...manifest.matchAll(/<activity\s[\s\S]*?<\/activity>/g)]
    .map(m => m[0]).filter(activity => activity.includes('android.intent.action.SEND_MULTIPLE'));
  assert.equal(handlers.length, 1);
  assert.match(handlers[0], /android:name="\.LemmaEntrance"/);
  assert.deepEqual([...handlers[0].matchAll(/android:mimeType="([^"]+)"/g)].map(m => m[1]), [
    'text/plain', 'application/pdf', 'application/x-tex', 'text/x-tex', 'text/markdown', 'text/x-markdown',
    'text/csv', 'text/comma-separated-values', 'application/csv', 'application/vnd.ms-excel',
    'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', 'text/tab-separated-values',
    'image/jpeg', 'image/png', 'image/webp',
  ]);
});
