// Phone walk screens (VP00 round 2): layout findings on a native screen, from its UI dump (uiautomator XML), so a
// screen the walk captures reports what it shows wrong without anyone opening the screenshot. The web side of the app
// has its own rules (walk/screens/web-helpers.js, measure()); here the dump's own nodes, outside any WebView or Gecko
// view (their contents are the page's, not the app's):
//   target-48    a clickable control smaller than 48 x 48 dp (Android's touch target; the app's v12 rule)
//   unnamed      a clickable control with no text and no description (a screen reader reads nothing)
//   off-screen   a clickable control that reaches past the screen's edge
//   under-bars   a clickable control under the status bar or the navigation bar (the window ignores the insets)
//   overlap      two clickable controls drawn over each other (one of them cannot be pressed)
//   blank        the screenshot is one flat colour although the dump has labels (the window painted nothing)
// Findings are grouped by rule, each with up to four examples, as the web rules are.

const area = box => Math.max(0, box[2] - box[0]) * Math.max(0, box[3] - box[1]);
const inside = (outer, box) => box[0] >= outer[0] && box[1] >= outer[1] && box[2] <= outer[2] && box[3] <= outer[3];

/** The nodes of a uiautomator dump with their attributes, box and depth (Gecko's and WebView's contents marked). */
export function parseDump(xml) {
  const list = [];
  const stack = [];
  for (const match of String(xml).matchAll(/<node\b([^>]*?)(\/?)>|<\/node>/g)) {
    if (match[0] === '</node>') {
      stack.pop();
      continue;
    }
    const attrs = {};
    for (const attr of match[1].matchAll(/([\w:-]+)="([^"]*)"/g)) {
      attrs[attr[1]] = attr[2].replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>')
        .replace(/&#10;/g, '\n').replace(/&amp;/g, '&');
    }
    const box = /\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]/.exec(attrs.bounds ?? '');
    attrs.box = box ? box.slice(1).map(Number) : [0, 0, 0, 0];
    const parent = stack.at(-1);
    attrs.web = Boolean(parent?.web) || /WebView$|GeckoView$|^org\.mozilla\./.test(attrs.class ?? '');
    attrs.depth = stack.length;
    list.push(attrs);
    if (match[2] !== '/') stack.push(attrs);
  }
  return list;
}

const nameOf = node => (node.text || node['content-desc'] || '').trim();
const describe = node => {
  const id = /:id\/(.+)$/.exec(node['resource-id'] ?? '')?.[1];
  const name = nameOf(node);
  return `${(node.class ?? 'view').split('.').pop()}${id ? `#${id}` : ''}${name ? ` "${name.slice(0, 40)}"` : ''} ${node.bounds ?? ''}`.trim();
};

/**
 * The findings on one native screen. `screen`: {width, height, dpi} of the display in pixels; `bars`: the status bar's
 * bottom and the navigation bar's top in pixels, when known; `blank`: the screenshot's flatness (png.mjs), when known.
 */
export function nativeFindings(xml, {screen = {}, bars = {}, blank, pkg} = {}) {
  const findings = [];
  const add = (rule, node, detail) => findings.push({rule, element: typeof node === 'string' ? node : describe(node), detail});
  const all = parseDump(xml);
  const dp = screen.dpi ? screen.dpi / 160 : undefined;
  // The app's own controls: its package (or any, when none is given), outside a page's contents, drawn on screen.
  const own = all.filter(node => !node.web && area(node.box) > 0 && (!pkg || node.package === pkg));
  const clickable = own.filter(node => node.clickable === 'true' && node.enabled !== 'false');
  for (const node of clickable) {
    const [x1, y1, x2, y2] = node.box;
    if (dp && ((x2 - x1) / dp < 47.5 || (y2 - y1) / dp < 47.5)) {
      add('target-48', node, `${Math.round((x2 - x1) / dp)} x ${Math.round((y2 - y1) / dp)} dp`);
    }
    // A clickable row named by its children (a list item with a title and a summary) has a name.
    const named = nameOf(node) || own.some(child => child !== node && nameOf(child) && inside(node.box, child.box) && child.depth > node.depth);
    if (!named) add('unnamed', node, 'no text or description, here or inside it');
    if (screen.width && screen.height && (x1 < 0 || y1 < 0 || x2 > screen.width || y2 > screen.height)) {
      add('off-screen', node, `past the edge of a ${screen.width} x ${screen.height} px screen`);
    }
    if (bars.statusBottom && y1 < bars.statusBottom && y2 > 0 && y2 <= bars.statusBottom + 8) {
      add('under-bars', node, `under the status bar (it ends at ${bars.statusBottom} px)`);
    }
    if (bars.navTop && y2 > bars.navTop + 8 && y1 >= bars.navTop - 8) add('under-bars', node, `under the navigation bar (it starts at ${bars.navTop} px)`);
  }
  // Leaves only: a row and the button inside it are not two controls over each other.
  const leaves = clickable.filter(node => !clickable.some(other => other !== node && other.depth > node.depth && inside(node.box, other.box)));
  for (let i = 0; i < leaves.length && i < 200; i += 1) {
    for (let j = i + 1; j < leaves.length && j < 200; j += 1) {
      const [a, b] = [leaves[i].box, leaves[j].box];
      const w = Math.min(a[2], b[2]) - Math.max(a[0], b[0]);
      const h = Math.min(a[3], b[3]) - Math.max(a[1], b[1]);
      const smaller = Math.min(area(a), area(b));
      if (w > 0 && h > 0 && smaller > 0 && (w * h) / smaller > 0.4) add('overlap', leaves[i], `under or over ${describe(leaves[j])}`);
    }
  }
  if (blank?.blank && all.filter(node => nameOf(node)).length > 3) {
    add('blank', 'screenshot', `one colour (${blank.colour}, ${Math.round(blank.share * 100)}% of the screen) while the UI dump has labels`);
  }
  const grouped = new Map();
  for (const item of findings) {
    const group = grouped.get(item.rule) ?? {rule: item.rule, count: 0, examples: []};
    group.count += 1;
    if (group.examples.length < 4) group.examples.push(`${item.element}: ${item.detail}`);
    grouped.set(item.rule, group);
  }
  return [...grouped.values()];
}

/** The status bar's bottom and the navigation bar's top in pixels, from `dumpsys window` (undefined when not found). */
export function systemBars(dumpsys) {
  const text = String(dumpsys);
  const frame = name => {
    const match = new RegExp(`type=${name}[^\\n]*?frame=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]`).exec(text);
    return match ? match.slice(1).map(Number) : undefined;
  };
  const status = frame('statusBars');
  const nav = frame('navigationBars');
  return {statusBottom: status && status[1] === 0 ? status[3] : undefined,
    navTop: nav && nav[3] > nav[1] && nav[1] > 0 ? nav[1] : undefined};
}
