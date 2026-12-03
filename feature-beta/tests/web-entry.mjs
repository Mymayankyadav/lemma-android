import { execFileSync } from 'node:child_process';
import { readFile, mkdtemp, rm } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { extname, join, resolve } from 'node:path';

const [apk, core, executablePath] = process.argv.slice(2);
if (!apk || !core) {
  throw new Error('Usage: node feature-beta/tests/web-entry.mjs APK PINNED_CORE_CHECKOUT [CHROMIUM]');
}
const requireCore = createRequire(resolve(core, 'package.json'));
const { chromium, expect } = requireCore('@playwright/test');
const root = await mkdtemp(join(tmpdir(), 'lemma-feature-web-'));
const types = {
  '.css': 'text/css', '.html': 'text/html', '.js': 'text/javascript',
  '.json': 'application/json', '.png': 'image/png', '.svg': 'image/svg+xml',
  '.wasm': 'application/wasm', '.woff2': 'font/woff2',
};
const server = createServer(async (request, response) => {
  const pathname = new URL(request.url, 'http://localhost').pathname;
  // Capacitor serves the root index for extensionless requests.
  const file = resolve(root, pathname === '/lemma/' ? 'index.html' : '.' + pathname);
  try {
    if (!file.startsWith(root + '/')) throw new Error('Outside bundle');
    response.setHeader('Content-Type', types[extname(file)] ?? 'application/octet-stream');
    response.end(await readFile(file));
  } catch {
    response.writeHead(404).end();
  }
});

let browser;
try {
  execFileSync('python3', ['-c', [
    'from pathlib import Path',
    'from sys import argv',
    'from zipfile import ZipFile',
    'with ZipFile(argv[1]) as apk:',
    '    for name in apk.namelist():',
    '        if not name.startswith("assets/public/") or name.endswith("/"): continue',
    '        path = Path(argv[2]) / name.removeprefix("assets/public/")',
    '        if not path.resolve().is_relative_to(Path(argv[2])): raise ValueError(name)',
    '        path.parent.mkdir(parents=True, exist_ok=True)',
    '        path.write_bytes(apk.read(name))',
  ].join('\n'), apk, root]);
  await new Promise(resolveListen => server.listen(0, '127.0.0.1', resolveListen));
  const origin = 'http://127.0.0.1:' + server.address().port;
  const entry = origin + '/lemma/?demo=1';
  browser = await chromium.launch({ executablePath });
  const context = await browser.newContext({
    locale: 'en-IN',
    timezoneId: 'Asia/Kolkata',
    viewport: { width: 390, height: 844 },
    reducedMotion: 'reduce',
    serviceWorkers: 'block',
  });
  context.setDefaultTimeout(10_000);
  const outbound = [];
  await context.route('**/*', route => {
    if (new URL(route.request().url()).origin === origin) return route.continue();
    outbound.push(new URL(route.request().url()).origin);
    return route.abort();
  });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', error => pageErrors.push(error.message));
  const nav = name => page.getByRole('navigation', { name: 'Main navigation' })
    .getByRole('link', { name, exact: true });
  const heading = name => page.getByRole('heading', { name, exact: true, level: 1 });
  const today = page.getByRole('main', { name: 'Today', exact: true });
  const capture = page.getByRole('button', { name: 'Capture', exact: true });
  const back = canGoBack => page.evaluate(canGoBack => window.lemmaCanaryBack(canGoBack), canGoBack);
  const settings = page.getByRole('navigation', { name: 'Page actions' })
    .getByRole('link', { name: 'Settings', exact: true });

  await page.goto(entry);
  await expect(today).toBeVisible();
  await expect(capture).toHaveAttribute('aria-haspopup', 'dialog');
  await nav('Paths').click();
  await expect(heading('Paths')).toBeVisible();
  await page.getByRole('link', { name: 'Real Analysis', exact: true }).click();
  await expect(heading('Real Analysis')).toBeVisible();
  await page.goBack();
  await expect(heading('Paths')).toBeVisible();
  console.log('PASS real bundle entry, Today and seeded study path');

  await nav('Calendar').click();
  await expect(heading('Calendar')).toBeVisible();
  await page.getByRole('navigation', { name: 'Calendar sections' })
    .getByRole('link', { name: /^Tasks\b/ }).click();
  await expect(page.getByRole('main', { name: 'Tasks', exact: true })).toBeVisible();
  console.log('PASS Calendar and its Tasks view');

  await capture.click();
  const draft = page.getByRole('textbox', { name: 'What do you want to add?' });
  await draft.fill('Synthetic back and resize check');
  expect(await back(true)).toBe('handled');
  const discard = page.getByRole('dialog', { name: 'Discard changes?', exact: true });
  await discard.getByRole('button', { name: 'Keep editing', exact: true }).click();
  await page.setViewportSize({ width: 844, height: 390 });
  await expect(draft).toHaveValue('Synthetic back and resize check');
  await expect(page).toHaveURL(/#\/tasks$/);
  await page.setViewportSize({ width: 390, height: 844 });
  expect(await back(true)).toBe('handled');
  await discard.getByRole('button', { name: 'Discard changes', exact: true }).click();
  await expect(draft).toHaveCount(0);
  await expect(page).toHaveURL(/#\/tasks$/);
  expect(await back(true)).toBe('handled');
  await expect(page.getByRole('main', { name: 'Calendar', exact: true })).toBeVisible();
  await page.goto(entry + '#/projects');
  await expect(heading('Paths')).toBeVisible();
  expect(await back(false)).toBe('handled');
  await expect(today).toBeVisible();
  expect(await back(true)).toBe('background');
  await expect(today).toBeVisible();
  console.log('PASS Core Back dispatch preserves dirty edits, handles navigation, and requests background at Today');

  await page.goto(entry);
  await settings.click();
  await page.getByRole('link', { name: /Data and account/ }).click();
  await page.getByRole('link', { name: 'Open saved notes' }).click();
  await expect(heading('Lemma Pad')).toBeVisible();
  const choose = async (label, name) => {
    const picker = page.getByRole('region', { name: 'Choose a Pad checkpoint' })
      .getByRole('button', { name: new RegExp('^' + label + ': ') });
    await picker.click();
    if (await picker.getAttribute('aria-haspopup') === 'listbox') {
      await page.getByRole('listbox', { name: label }).getByRole('option', { name }).click();
    } else {
      await page.getByRole('dialog', { name: label }).getByRole('radio', { name }).click();
    }
  };
  await choose('Path', 'Real Analysis');
  await choose('Checkpoint', /^CP4 · /);
  const notes = page.getByRole('textbox', { name: 'Pad notes' });
  const syntheticNote = 'Synthetic beta proof for compactness.';
  await notes.fill(syntheticNote);
  await page.getByRole('button', { name: 'Save draft' }).click();
  await expect(page.getByText('Saved on this device.', { exact: true })).toBeVisible();
  await page.reload();
  await expect(notes).toHaveValue(syntheticNote);
  await choose('Checkpoint', /^CP2 · /);
  await expect(notes).toHaveValue('');
  await notes.fill('Unsaved synthetic Pad draft');
  expect(await back(false)).toBe('handled');
  const padGuard = page.getByRole('dialog', { name: 'Save your Pad before leaving?', exact: true });
  await padGuard.getByRole('button', { name: 'Keep editing', exact: true }).click();
  await expect(padGuard).toBeHidden();
  await expect(notes).toHaveValue('Unsaved synthetic Pad draft');
  expect(await back(false)).toBe('handled');
  await expect(padGuard).toBeVisible();
  await padGuard.getByRole('button', { name: 'Discard and leave', exact: true }).click();
  await expect(today).toBeVisible();
  console.log('PASS Pad write, reload, checkpoint scoping and dirty-route Back');

  await page.goto(entry);
  await settings.click();
  await page.getByRole('link', { name: /Beta testing and diagnostics/ }).click();
  const beta = page.getByRole('switch', { name: 'Beta testing', exact: true });
  await expect(beta).not.toBeChecked();
  await beta.click();
  await expect(beta).toBeChecked();
  await nav('Today').click();
  await expect(capture).toHaveAttribute('aria-haspopup', 'menu');
  const item = name => page.getByRole('menu', { name: 'Add', exact: true })
    .getByRole('menuitem', { name, exact: true });
  await capture.click();
  await item('Open Money').click();
  await expect(page.getByRole('heading', { name: /safe to spend until/i })).toBeVisible();
  await page.getByRole('button', { name: 'Log money', exact: true }).click();
  const merchant = 'Synthetic beta merchant';
  await page.getByRole('textbox', { name: 'Amount (₹)', exact: true }).fill('120');
  await page.getByText('Add merchant or note', { exact: true }).click();
  await page.getByRole('textbox', { name: 'Merchant or item', exact: true }).fill(merchant);
  await page.getByRole('button', { name: 'Add ₹120 spend', exact: true }).click();
  await expect(page).toHaveURL(/#\/money\/spend$/);
  await page.reload();
  await expect(page.getByRole('link').filter({
    has: page.getByText(merchant, { exact: true }),
  })).toBeVisible();
  console.log('PASS opt-in Money opens and keeps a synthetic entry after reload');

  await nav('Today').click();
  await capture.click();
  await item('Quick capture').click();
  const quick = page.getByRole('dialog', { name: 'Quick capture', exact: true });
  const syntheticCapture = 'Synthetic feature canary capture.';
  await quick.getByRole('textbox', { name: 'Quick capture text' }).fill(syntheticCapture);
  await quick.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(page.getByText('Saved for sorting', { exact: true })).toBeVisible();
  await page.reload();
  await capture.click();
  await item('Quick capture').click();
  await expect(quick.getByText(syntheticCapture, { exact: true })).toBeVisible();
  console.log('PASS text Quick capture writes and is visible after reload');

  await page.goto(origin + '/lemma/?demo=0');
  await expect(today).toBeVisible();
  expect(outbound).toEqual([]);
  expect(pageErrors).toEqual([]);
  console.log('PASS demo cannot switch to live and no external requests were observed');
} finally {
  if (browser) await browser.close();
  server.close();
  await rm(root, { recursive: true, force: true });
}
