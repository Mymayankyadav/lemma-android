// Phone walk fixture site (Owner, 12 Dec 2026: "Create example datasets for testing everything like how webpage loading
// and other important things"). Node 22 built-ins only. Serves this folder and a few test routes on 0.0.0.0 and logs
// one JSON line per request to stdout so the walk can tell which requests reached the server.
//   node walk/fixtures/serve.mjs            (port from WALK_PORT, default 8765)
import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';
import {extname, join, normalize, sep} from 'node:path';
import {fileURLToPath} from 'node:url';

const root = fileURLToPath(new URL('.', import.meta.url));
const port = Number(process.env.WALK_PORT || 8765);
const types = {
  '.html': 'text/html; charset=utf-8', '.css': 'text/css; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.png': 'image/png', '.svg': 'image/svg+xml', '.txt': 'text/plain; charset=utf-8', '.json': 'application/json',
  '.pdf': 'application/pdf',
};
// Files of walk/datasets the browser opens as pages (VP00 round 2): /handout.pdf is the PDF the share checks send.
const datasets = {'/handout.pdf': 'walk-handout.pdf'};
const datasetDir = fileURLToPath(new URL('../datasets/', import.meta.url));

function log(entry) {
  process.stdout.write(`${JSON.stringify({time: new Date().toISOString(), ...entry})}\n`);
}

function page(title, marker, body) {
  return `<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>${title}</title>
<style>body{font:18px/1.5 system-ui,sans-serif;margin:24px;max-width:40em;color:#141413;background:#faf9f5}
.marker{font:600 14px monospace;color:#5e5d59}</style></head><body>
<p class="marker">${marker}</p>${body}<p><a href="/index.html">Back to the walk index</a></p></body></html>`;
}

const statusPages = {
  404: page('Walk · Not found', 'WALK-STATUS-404-OK', '<h1>Fixture site: page not found (404)</h1><p>This is the fixture site\'s own 404 page.</p>'),
  500: page('Walk · Server error', 'WALK-STATUS-500-OK', '<h1>Fixture site: server error (500)</h1><p>This is the fixture site\'s own 500 page.</p>'),
};

function send(res, status, body, headers = {}) {
  res.writeHead(status, {'cache-control': 'no-store', ...headers});
  res.end(body);
}

async function handle(req, res, url, entry) {
  const path = url.pathname;
  if (path === '/slow') {
    const ms = Math.min(Math.max(Number(url.searchParams.get('ms') ?? 4000) || 0, 0), 60_000);
    entry.waited = ms;
    await new Promise(resolve => setTimeout(resolve, ms));
    return send(res, 200, page('Walk · Slow', 'WALK-SLOW-OK', `<h1>Slow page</h1><p>The server waited ${ms} ms before answering.</p>`),
      {'content-type': types['.html']});
  }
  if (path === '/redirect') {
    const to = url.searchParams.get('to') ?? '/article.html';
    // Only same-site paths: the fixture never redirects off the server.
    const target = /^\/[A-Za-z0-9._/?=&-]*$/.test(to) ? to : '/article.html';
    entry.to = target;
    return send(res, 302, '', {location: target});
  }
  const status = /^\/status\/(404|500)$/.exec(path);
  if (status) return send(res, Number(status[1]), statusPages[status[1]], {'content-type': types['.html']});
  if (path === '/download') {
    const mb = Math.min(Math.max(Math.floor(Number(url.searchParams.get('mb') ?? 1)) || 1, 1), 20);
    const chunk = Buffer.alloc(1024 * 1024);
    res.writeHead(200, {'content-type': 'application/octet-stream', 'content-length': String(mb * chunk.length),
      'content-disposition': `attachment; filename="walk-download-${mb}mb.bin"`, 'cache-control': 'no-store'});
    let sent = 0;
    for (let i = 0; i < mb; i += 1) {
      if (res.destroyed) break;
      if (!res.write(chunk)) await new Promise(resolve => { res.once('drain', resolve); res.once('close', resolve); });
      sent += chunk.length;
    }
    entry.bytes = sent;
    return res.end();
  }
  if (path === '/drip') {
    res.writeHead(200, {'content-type': types['.html'], 'cache-control': 'no-store'});
    res.write('<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" ' +
      'content="width=device-width, initial-scale=1"><title>Walk · Drip</title></head><body>' +
      '<p>WALK-DRIP-OK</p><h1>Drip page</h1><p>This page arrives in five parts, one a second.</p>');
    for (let i = 1; i <= 5; i += 1) {
      await new Promise(resolve => setTimeout(resolve, 1_000));
      if (res.destroyed) break;
      res.write(`<p>Part ${i} of 5 arrived.</p>`);
    }
    entry.parts = 5;
    return res.end('<p>WALK-DRIP-DONE</p></body></html>');
  }
  if (path === '/echo') {
    if (req.method !== 'POST') return send(res, 405, 'POST only', {allow: 'POST', 'content-type': types['.txt']});
    let body = '';
    for await (const part of req) {
      body += part;
      if (body.length > 64 * 1024) break;
    }
    // Field names only: never log or echo values (the form has a password field).
    const names = [...new URLSearchParams(body).keys()].map(name => name.replace(/[^\w.-]/g, '').slice(0, 40));
    entry.fields = names;
    const items = names.map(name => `<li>${name}</li>`).join('');
    return send(res, 200, page('Walk · Echo', 'WALK-ECHO-OK',
      `<h1>The server received these fields</h1><ul>${items}</ul><p>Values are not shown or kept.</p>`),
    {'content-type': types['.html']});
  }
  if (datasets[path]) {
    const data = await readFile(join(datasetDir, datasets[path]));
    return send(res, 200, data, {'content-type': types[extname(datasets[path])] ?? 'application/octet-stream'});
  }
  const relative = path === '/' ? 'index.html' : decodeURIComponent(path).replace(/^\/+/, '');
  const file = normalize(join(root, relative));
  if (!file.startsWith(root) || relative.split(/[\\/]/).some(part => part.startsWith('.')) || file.endsWith('.mjs') ||
      file.split(sep).includes('node_modules')) {
    return send(res, 404, statusPages[404], {'content-type': types['.html']});
  }
  try {
    const data = await readFile(file);
    return send(res, 200, data, {'content-type': types[extname(file)] ?? 'application/octet-stream'});
  } catch {
    return send(res, 404, statusPages[404], {'content-type': types['.html']});
  }
}

const server = createServer((req, res) => {
  const started = Date.now();
  const url = new URL(req.url ?? '/', 'http://fixture.invalid');
  const entry = {method: req.method, path: url.pathname, query: url.search || undefined};
  res.on('close', () => log({...entry, status: res.statusCode, ms: Date.now() - started, complete: res.writableFinished}));
  handle(req, res, url, entry).catch(error => {
    entry.error = String(error?.message ?? error).slice(0, 200);
    if (!res.headersSent) send(res, 500, statusPages[500], {'content-type': types['.html']});
    else res.destroy();
  });
});
// A browser that tries https:// on this plain-http port sends a TLS handshake; log it so the walk can see the attempt.
server.on('clientError', (error, socket) => {
  log({method: 'TLS?', path: '', status: 0, ms: 0, clientError: error.code ?? String(error.message).slice(0, 80)});
  socket.destroy();
});
server.listen(port, '0.0.0.0', () => log({ready: true, port}));
