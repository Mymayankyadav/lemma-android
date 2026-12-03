import { createHash } from 'node:crypto'
import { readFileSync, writeFileSync } from 'node:fs'

const [tokensFile, cssFile, output] = process.argv.slice(2)
const design = readFileSync(tokensFile)
const css = readFileSync(cssFile)
const { colourThemes, raw } = JSON.parse(design)
const roles = [
  'surface.page', 'surface.raised', 'text.primary', 'text.secondary', 'text.tertiary',
  'text.on-action', 'action.bg', 'action.hover', 'action.pressed', 'focus.ring',
  'border.default', 'border.strong', 'link.fg',
]
const emphasized = {
  'text.secondary': 'text.primary',
  'text.tertiary': 'text.primary',
  'border.default': 'border.strong',
}
const hash = (value) => createHash('sha256').update(value).digest('hex')
const palettes = Object.fromEntries(Object.entries(colourThemes).flatMap(([id, theme]) => {
  const values = { ...raw[theme.mode], ...theme.raw }
  const palette = (highContrast) => Object.fromEntries(roles.map((role) => [
    role,
    values[(highContrast && emphasized[role]) || role].$value.toUpperCase(),
  ]))
  return [[id, palette(false)], [id + '-high', palette(true)]]
}))

// Cross-check the screenshot paint roles against the separately generated web CSS.
for (const [id, selector] of [
  ['warm-paper', '[data-v7][data-theme="graph"]'],
  ['warm-graphite', '[data-v7][data-theme="graph-night"]'],
]) {
  const block = css.toString().split(selector + ' {\n')[1]?.split('}')[0]
  for (const role of ['surface.page', 'surface.raised', 'action.bg']) {
    const cssRole = '--v7-role-' + role.replace('.', '-')
    const web = block?.split(cssRole + ': ')[1]?.split(';')[0].toUpperCase()
    if (web !== palettes[id][role]) throw new Error(`Core CSS differs for ${id} ${role}`)
  }
}

writeFileSync(output, JSON.stringify({
  designSha256: hash(design),
  cssSha256: hash(css),
  palettes,
}, null, 2) + '\n')
