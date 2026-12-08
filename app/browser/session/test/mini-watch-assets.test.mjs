// LEMMA_B39_SOURCE=/checkout/lemma-browser node --test app/browser/session/test/mini-watch-assets.test.mjs
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, extname, join, resolve, sep } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { JSDOM } from 'jsdom';
import ts from 'typescript';

const stage = fileURLToPath(new URL('../stage-mini-watch-assets.sh', import.meta.url));
const build = fileURLToPath(new URL('../../build/', import.meta.url));
const view = 'view/lemma-view';
const guard = 'guard/src/main/assets/lemma-guard/guard.mjs';
const privacy = 'pagemap/lemma-page-map/privacy.js';
const pageMap = 'pagemap/lemma-page-map/page-map.js';

function fixture(root) {
  const source = {
    [`${view}/manifest.json`]: JSON.stringify({
      background: { page: 'background.html' },
      content_scripts: [{ js: ['privacy.js', 'page-map.js', 'lease.js', 'view.js', 'start.js'], css: ['view.css'] }],
    }),
    [`${view}/background.html`]: '<script src="settings.js"></script><script src="guard-start.mjs" type="module"></script>',
    [`${view}/guard-start.mjs`]: 'import { installWatchGuard } from "./guard.mjs"; installWatchGuard();',
    [`${view}/settings.js`]: 'globalThis.fixtureSettings = {};',
    [`${view}/lease.js`]: 'globalThis.fixtureLease = {};',
    [`${view}/view.js`]: 'globalThis.fixtureView = {};',
    [`${view}/start.js`]: 'globalThis.fixtureStart = true;',
    [`${view}/view.css`]: 'body { display: block; }',
    [guard]: 'export function installWatchGuard() {}',
    [privacy]: 'globalThis.fixturePrivacy = {};',
    [pageMap]: 'globalThis.fixturePageMap = {};',
  };
  for (const [relative, contents] of Object.entries(source)) {
    const destination = join(root, relative);
    mkdirSync(dirname(destination), { recursive: true });
    writeFileSync(destination, contents);
  }
  return root;
}

function moduleImports(path, source) {
  const tree = ts.createSourceFile(path, source, ts.ScriptTarget.Latest, true, ts.ScriptKind.JS);
  const imports = [];
  function inspect(node) {
    const specifier = ts.isImportDeclaration(node) || ts.isExportDeclaration(node) ? node.moduleSpecifier
      : ts.isCallExpression(node) && node.expression.kind === ts.SyntaxKind.ImportKeyword ? node.arguments[0] : null;
    if (specifier && ts.isStringLiteralLike(specifier)) imports.push(specifier.text);
    ts.forEachChild(node, inspect);
  }
  inspect(tree);
  return imports;
}

function assertPackagedReferences(extension) {
  const visited = new Set();
  function visit(parent, relative) {
    const path = resolve(parent, relative);
    assert.ok(path.startsWith(extension + sep), `asset escapes lemma-view: ${relative}`);
    if (visited.has(path)) return;
    visited.add(path);
    const source = readFileSync(path, 'utf8');
    assert.ok(source.trim(), `empty Watch asset: ${relative}`);
    if (extname(path) === '.html') {
      const { window } = new JSDOM(source);
      try {
        for (const script of window.document.querySelectorAll('script[src]')) {
          visit(dirname(path), script.getAttribute('src'));
        }
      } finally {
        window.close();
      }
    } else if (['.js', '.mjs'].includes(extname(path))) {
      for (const specifier of moduleImports(path, source)) visit(dirname(path), specifier);
    }
  }
  const manifest = JSON.parse(readFileSync(join(extension, 'manifest.json'), 'utf8'));
  visit(extension, manifest.background.page);
  for (const group of manifest.content_scripts) {
    for (const relative of [...(group.js ?? []), ...(group.css ?? [])]) visit(extension, relative);
  }
  for (const required of ['guard.mjs', 'privacy.js', 'page-map.js']) {
    assert.ok(visited.has(join(extension, required)), `Watch does not load ${required} from the package`);
  }
}

test('Watch stages the complete built-in extension from the prepared Kit', t => {
  mkdirSync(build, { recursive: true });
  const temporary = mkdtempSync(join(build, 'mini-watch-assets-'));
  t.after(() => rmSync(temporary, { recursive: true, force: true }));
  const source = process.env.LEMMA_B39_SOURCE ? resolve(process.env.LEMMA_B39_SOURCE, 'guard-extension')
    : fixture(join(temporary, 'guard-extension'));
  const output = join(temporary, 'assets');
  const extension = join(output, 'lemma-view');

  execFileSync('bash', [stage, source, output]);
  assert.deepEqual(readdirSync(output), ['lemma-view']);
  assertPackagedReferences(extension);
  assert.deepEqual(readFileSync(join(extension, 'manifest.json')), readFileSync(join(source, view, 'manifest.json')));
  for (const [name, path] of [['guard.mjs', guard], ['privacy.js', privacy], ['page-map.js', pageMap]]) {
    assert.deepEqual(readFileSync(join(extension, name)), readFileSync(join(source, path)), `${name} must use the prepared Kit bytes`);
  }

  writeFileSync(join(extension, 'old-debug-fixture.js'), 'stale build output');
  execFileSync('bash', [stage, source, output]);
  assert.equal(readdirSync(extension).includes('old-debug-fixture.js'), false);
  assertPackagedReferences(extension);
});
