// UI audit crawler (Owner, 12 Dec 2026): opens the menus, sheets, pickers and dialogs a web screen offers, one control
// at a time, and asks the context to capture each. The context (`ctx`) is the Android audit's (WebView over CDP, adb
// screenshots) or the local harness's (Chromium); this file only decides what to press. Needs walk/audit/web-helpers.js
// injected in the page.
//
//   ctx.eval(expression)         run in the page, returns the value
//   ctx.shot({screen, steps})    capture the current screen; the name is `<area>-<screen>` plus day/night
//   ctx.escape()                 a real Escape key press
//   ctx.back()                   the Android Back key (nothing in the local harness)
//   ctx.wait(ms)
//   ctx.nativeOverlay()          true when a native dialog (a date or time picker) is on top of the WebView
//   ctx.goto(path)               open a route and let it settle

/** Names that change data, leave the screen for good or end something: never pressed by the crawl. */
export const DENY = /\b(delete|remove|erase|sign out|log out|logout|reset|clear|discard|revoke|disconnect|unlink|stop|end session|finish|submit|send|post|pay|paid|mark|approve|reject|accept|archive|complete|done|undo|restore|sync|upgrade|buy|purchase|publish|download|save|confirm|continue|cancel|close|dismiss|back|ok|yes|no|skip|snooze|dismissed|decline|forget|wipe|deactivate|deny|ignore|not now|later|hide|defer|move|duplicate|cancel|trash|block|mute|lock|turn off|disable|enable|connect|allow|grant|authorize|pair|unpair|install|start|begin|play|increase|decrease|plus|minus)\b/i;

export const slug = text => String(text).toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 40) || 'item';

/** One key for the same control on every screen: digits and the name after "for" are dropped. */
export function normalize(label) {
  return label.toLowerCase().replace(/^(actions|options|more|add) (for|to) .*$/, '$1 $2 *').replace(/\d+/g, '#').trim();
}

export function pickCandidates(list, seen, {max = 3, allowDock = false} = {}) {
  const out = [];
  for (const item of list) {
    if (out.length >= max) break;
    if (!item.label || DENY.test(item.label) || (item.inDock && !allowDock)) continue;
    const interesting = item.popup || item.expanded !== '' || /^(date|time|datetime-local|month|week)$/.test(item.type) ||
      item.tag === 'select' || /actions|more|menu|filter|sort|options|choose|select|period|range|calendar view|settings|search|info|why|share|account|categor|date|time|repeat|reminder|priority|duration|update|add\b|new\b|create|edit/i.test(item.label);
    if (!interesting) continue;
    const key = normalize(item.label);
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(item);
  }
  return out;
}

const q = JSON.stringify;
const stripQuery = hash => hash.replace(/^#/, '').split('?')[0];

/** Close whatever is open on top of the screen and make sure the route is still the one under test. */
export async function closeAll(ctx, route, {native = false} = {}) {
  for (let attempt = 0; attempt < 4; attempt += 1) {
    if (native && attempt < 2 && await ctx.nativeOverlay()) { await ctx.back(); await ctx.wait(700); continue; }
    if (!(await ctx.eval('__audit.layers()'))) break;
    if (attempt === 0) await ctx.escape(); else await ctx.eval('__audit.closeTop()');
    await ctx.wait(700);
  }
  const hash = await ctx.eval('__audit.hash()');
  if (stripQuery(hash) !== stripQuery(route.path) || (await ctx.eval('__audit.layers()'))) await ctx.goto(route.path);
}

async function reopen(ctx, route, opener) {
  await closeAll(ctx, route);
  return ctx.eval(`__audit.click('page', ${opener.index}, ${q(opener.label)}) || __audit.clickMatch('page', ${q('^' + opener.label.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '$')})`);
}

/** Press one control, capture what it opened, close it. Returns what happened. */
export async function probeOne(ctx, route, control, {scope = 'page', depth = 0, parent = ''} = {}) {
  const base = `${route.name}--${parent}${slug(control.label)}`;
  const how = `${parent ? parent.replace(/--/g, ' > ') : ''}press "${control.label}"`;
  const opened = await ctx.eval(`__audit.click(${q(scope)}, ${control.index}, ${q(control.label)})`);
  if (!opened) { ctx.log(`${how} on #${route.path}: the control was gone when the audit came back to it`); return 'gone'; }
  await ctx.wait(opened === 'picker' ? 1800 : 1200);
  const hash = await ctx.eval('__audit.hash()');
  const native = opened === 'picker' ? await ctx.nativeOverlay() : false;
  const layer = await ctx.eval('__audit.layer()');
  if (stripQuery(hash) !== stripQuery(route.path) && !layer && !native) {
    await ctx.shot({screen: `${base}-opens-${slug(stripQuery(hash))}`, steps: `${how} on #${route.path}; it navigated to ${hash}`, path: stripQuery(hash)});
    await ctx.goto(route.path);
    return 'navigated';
  }
  if (!layer && !native) {
    ctx.log(`${how} on #${route.path}: nothing opened, the screen changed in place`);
    await closeAll(ctx, route, {native: opened === 'picker'});
    return 'in-place';
  }
  await ctx.shot({screen: base, steps: `${how} on #${route.path}`,
    note: native ? 'native picker' : `${layer.kind}: ${layer.label || layer.text.slice(0, 60)}`});
  if (native) { await closeAll(ctx, route, {native: true}); return 'native'; }
  if (layer.kind === 'menu' && depth === 0) {
    const items = (await ctx.eval('__audit.controls("layer")')).filter(item => item.label && !DENY.test(item.label));
    for (const item of items.slice(0, 9)) {
      const again = await reopen(ctx, route, control);
      if (!again) break;
      await ctx.wait(900);
      const current = (await ctx.eval('__audit.controls("layer")')).find(entry => entry.label === item.label) ?? item;
      await probeOne(ctx, route, current, {scope: 'layer', depth: depth + 1, parent: `${slug(control.label)}--`});
    }
  } else if (layer.kind === 'dialog' && depth < 2) {
    // Inside a sheet: its pickers and menus (dates, times, selects, option buttons).
    const inner = pickCandidates(await ctx.eval('__audit.controls("layer")'), ctx.seen, {max: 3});
    for (const item of inner) {
      if (ctx.outOfTime()) break;
      if (!(await ctx.eval('__audit.layers()'))) {
        if (depth > 0 || !(await reopen(ctx, route, control))) break;
        await ctx.wait(900);
      }
      await probeOne(ctx, route, item, {scope: 'layer', depth: depth + 1, parent: `${slug(control.label)}--`});
    }
  }
  if (layer.kind === 'dialog' && depth <= 1 && ctx.afterSheet && (await ctx.eval('__audit.layers()'))) await ctx.afterSheet(route, base);
  await closeAll(ctx, route);
  return 'opened';
}

/** Press the page's menus, sheets and pickers (a few per screen; the same control on another screen is skipped). */
export async function crawlPage(ctx, route, {max = 3} = {}) {
  const list = await ctx.eval('__audit.controls("page")');
  for (const control of pickCandidates(list, ctx.seen, {max})) {
    if (ctx.outOfTime()) return;
    try { await probeOne(ctx, route, control); } catch (error) { await ctx.unreached(`${route.name}--${slug(control.label)}`, `press "${control.label}" on #${route.path}`, String(error.message).slice(0, 160)); await ctx.goto(route.path); }
  }
}

/** A sheet's discard-changes confirmation: type into its first field, then try to close it. */
export async function discardProbe(ctx, route, base) {
  const field = await ctx.eval('__audit.typeFirst("Audit text")');
  if (!field) return 'no text field';
  await ctx.wait(500);
  const closed = await ctx.eval('__audit.closeTop()') ?? (await ctx.escape(), 'Escape');
  await ctx.wait(1000);
  const layer = await ctx.eval('__audit.layer()');
  if (layer && /discard|unsaved|keep editing|lose/i.test(layer.text)) {
    await ctx.shot({screen: `${base}--discard-changes`, steps: `type into "${field}", then close the sheet with ${closed}`, note: layer.text});
    await ctx.eval(`__audit.clickMatch('layer', '^(keep editing|cancel|stay)')`);
    await ctx.wait(500);
    await ctx.eval(`__audit.clickMatch('layer', '^(discard|leave|close without)')`);
    await ctx.wait(700);
    return 'confirm';
  }
  return 'no confirm: ' + (layer ? layer.text.slice(0, 80) : 'the sheet closed');
}
