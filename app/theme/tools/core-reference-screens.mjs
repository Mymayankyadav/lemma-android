import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdirSync, readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'

const [core, output] = process.argv.slice(2).map((path) => resolve(path))
const pin = '5bde5337f1ca630fde9111eda5820cddeceee9cd'
const css = execFileSync('git', ['-C', core, 'show', pin + ':src/ui/v7/tokens.css'], { encoding: 'utf8' })
const { palettes } = JSON.parse(readFileSync(new URL('../fixture/src/main/assets/core-palettes.json', import.meta.url), 'utf8'))
const { chromium } = createRequire(resolve(core, 'package.json'))('playwright')
const browser = await chromium.launch({ executablePath: process.env.A15_CHROMIUM || '/usr/bin/chromium', headless: true })
mkdirSync(output, { recursive: true })
try {
  const page = await browser.newPage({ viewport: { width: 360, height: 320 } })
  await page.route('**/*', (route) => route.abort())
  const roles = ['surface.page', 'surface.raised', 'action.bg']
  for (const [id, graph] of [['warm-paper', 'graph'], ['warm-graphite', 'graph-night']]) {
    for (const beta of [false, true]) {
      await page.setContent(
        '<html data-v7 data-theme="' + graph + '" data-colour-theme="' + id + '"' +
        (beta ? ' data-v7-beta' : '') +
        '><style>' + css + '</style><style>' +
        'body{margin:0;padding:24px;background:var(--v7-role-surface-page);color:var(--v7-role-text-primary);font:16px sans-serif}' +
        'section{padding:20px;background:var(--v7-role-surface-raised);border-radius:12px}' +
        'button{border:0;padding:12px;color:var(--v7-role-text-on-action);background:var(--v7-role-action-bg);border-radius:8px}' +
        '</style><h1>Study review</h1><section>Proof practice<p><button>Continue</button></p></section></html>',
      )
      const measured = await page.evaluate(() => ['body', 'section', 'button'].map((selector) => {
        const rgb = getComputedStyle(document.querySelector(selector)).backgroundColor
        return '#' + rgb.match(/\d+/g).map((part) => Number(part).toString(16).padStart(2, '0')).join('').toUpperCase()
      }))
      if (!beta) assert.deepEqual(measured, roles.map((role) => palettes[id][role]), id)
      const name = id + (beta ? '-beta-css' : '-core-css')
      await page.screenshot({ path: resolve(output, name + '.png') })
      console.log(name, Object.fromEntries(roles.map((role, index) => [role, measured[index]])))
    }
  }
} finally {
  await browser.close()
}
