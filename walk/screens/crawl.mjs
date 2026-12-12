// Phone walk screens (VP00, 12 Dec 2026): finds the sheets, menus, pickers, dialogs and tabs a web screen offers that
// walk/screens.json does not list, one control at a time, and asks the walk to capture each. From Control's UI audit
// crawler (lemma-android claude/android-ui-audit, walk/audit/crawl.mjs). The context (`ctx`) is the walk's: the app's
// WebView over the DevTools protocol with walk/screens/web-helpers.js injected, and adb for the keys. This file only
// decides what to press; it never presses a control whose name changes data, leaves for good or ends something.
//
//   ctx.eval(expression)         run in the page (with window.__walk), returns the value
//   ctx.shot({screen, steps, note, path})   capture the current screen as a discovered screen
//   ctx.unreached(screen, steps, reason)    list a discovered screen that could not be captured
//   ctx.escape() / ctx.back()    a real Escape key press / the Android Back key
//   ctx.wait(ms), ctx.log(text), ctx.outOfTime()
//   ctx.nativeOverlay()          true when a native dialog (a date or time picker) is on top of the WebView
//   ctx.goto(path)               open a route and let it settle (a fresh load when a layer stays open)
//   ctx.known(path)              true when walk/screens.json lists the route as a screen of its own
//   ctx.covered(label)           true when walk/screens.json already presses that control from this screen (optional)
//   ctx.seen                     a Set shared by the whole walk: one control name is probed once

/** Names that change data, leave the screen for good or end something: never pressed by the crawl. */
export const DENY = /\b(delete|remove|erase|sign out|log out|logout|reset|clear|discard|revoke|disconnect|unlink|stop|end session|finish|submit|send|post|pay|paid|mark|approve|reject|accept|archive|complete|done|undo|restore|sync|upgrade|buy|purchase|publish|download|save|confirm|continue|cancel|close|dismiss|back|ok|yes|no|skip|snooze|dismissed|decline|forget|wipe|deactivate|deny|ignore|not now|later|hide|defer|move|duplicate|trash|(?<!\b(?:a|edit|time) )block|mute|lock|turn off|disable|enable|connect|allow|grant|authorize|pair|unpair|install|start|begin|play|increase|decrease|plus|minus|record|log|import|export|share|copy|replace|reverse|split|commit|roll back|rollback|grade|again|hard|good|easy|retry|try again)\b/i;

export const slug = text => String(text).toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 40) || 'item';

/** One key for the same control on every screen: digits and the name after "for" are dropped. */
export function normalize(label) {
  return String(label).toLowerCase().replace(/^(actions|options|more|add) (for|to) .*$/, '$1 $2 *').replace(/\d+/g, '#').trim();
}

/** The controls worth pressing on a screen: menus, sheets and pickers, not yet pressed anywhere else, at most `max`. */
export function pickCandidates(list, seen, {max = 3, allowNav = false} = {}) {
  const out = [];
  for (const item of list) {
    if (out.length >= max) break;
    if (!item.label || DENY.test(item.label) || (item.inNav && !allowNav)) continue;
    const interesting = item.popup || item.expanded !== '' || /^(date|time|datetime-local|month|week)$/.test(item.type) ||
      item.tag === 'select' || /actions|more|menu|filter|sort|options|choose|select|period|range|view|settings|search|info|why|account|categor|date|time|repeat|reminder|priority|duration|update|add\b|new\b|create|edit|details|layers|display|contents|marks|tools|switch/i.test(item.label);
    if (!interesting) continue;
    const key = normalize(item.label);
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(item);
  }
  return out;
}

const q = JSON.stringify;
const stripQuery = hash => String(hash).replace(/^#/, '').split('?')[0];
const escapeRe = text => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/** Close whatever is open on top of the screen and make sure the route is still the one under test. */
export async function closeAll(ctx, screen, {native = false} = {}) {
  for (let attempt = 0; attempt < 4; attempt += 1) {
    if (native && attempt < 2 && await ctx.nativeOverlay()) {
      await ctx.back();
      await ctx.wait(700);
      continue;
    }
    if (!(await ctx.eval('__walk.layers()'))) break;
    if (attempt === 0) await ctx.escape();
    else await ctx.eval('__walk.closeTop()');
    await ctx.wait(700);
  }
  const hash = await ctx.eval('__walk.hash()');
  if (stripQuery(hash) !== stripQuery(screen.path) || (await ctx.eval('__walk.layers()'))) await ctx.goto(screen.path);
}

async function reopen(ctx, screen, opener) {
  await closeAll(ctx, screen);
  return ctx.eval(`__walk.click('page', ${opener.index}, ${q(opener.label)}) || ` +
    `__walk.clickMatch('page', ${q(`^${escapeRe(opener.label)}$`)})`);
}

/** Press one control, capture what it opened, close it. Returns what happened. */
export async function probeOne(ctx, screen, control, {scope = 'page', depth = 0, parent = ''} = {}) {
  const base = `${screen.id}--${parent}${slug(control.label)}`;
  const how = `${parent ? `${parent.replace(/--/g, ' > ')}` : ''}press "${control.label}"`;
  const opened = await ctx.eval(`__walk.click(${q(scope)}, ${control.index}, ${q(control.label)})`);
  if (!opened) {
    ctx.log(`${how} on #${screen.path}: the control was gone when the walk came back to it`);
    return 'gone';
  }
  await ctx.wait(opened === 'picker' ? 1_800 : 1_200);
  const hash = await ctx.eval('__walk.hash()');
  const native = opened === 'picker' ? await ctx.nativeOverlay() : false;
  const layer = await ctx.eval('__walk.layer()');
  if (stripQuery(hash) !== stripQuery(screen.path) && !layer && !native) {
    const path = stripQuery(hash);
    if (ctx.known(path)) ctx.log(`${how} on #${screen.path} opened #${path}, a screen of its own in walk/screens.json`);
    else await ctx.shot({screen: `${base}-opens-${slug(path)}`, steps: `${how} on #${screen.path}; it opened #${path}`, path});
    await ctx.goto(screen.path);
    return 'navigated';
  }
  if (!layer && !native) {
    ctx.log(`${how} on #${screen.path}: nothing opened, the screen changed in place`);
    await closeAll(ctx, screen, {native: opened === 'picker'});
    return 'in-place';
  }
  await ctx.shot({screen: base, steps: `${how} on #${screen.path}`,
    note: native ? 'a native picker' : `${layer.kind}: ${layer.label || layer.text.slice(0, 60)}`});
  if (native) {
    await closeAll(ctx, screen, {native: true});
    return 'native';
  }
  if (layer.kind === 'menu' && depth === 0) {
    const items = (await ctx.eval('__walk.controls("layer")')).filter(item => item.label && !DENY.test(item.label));
    for (const item of items.slice(0, 9)) {
      if (ctx.outOfTime()) break;
      if (!(await reopen(ctx, screen, control))) break;
      await ctx.wait(900);
      const current = (await ctx.eval('__walk.controls("layer")')).find(entry => entry.label === item.label) ?? item;
      await probeOne(ctx, screen, current, {scope: 'layer', depth: depth + 1, parent: `${slug(control.label)}--`});
    }
  } else if (layer.kind === 'dialog' && depth < 2) {
    // Inside a sheet: its pickers and menus (dates, times, selects, option buttons).
    const inner = pickCandidates(await ctx.eval('__walk.controls("layer")'), ctx.seen, {max: 3});
    for (const item of inner) {
      if (ctx.outOfTime()) break;
      if (!(await ctx.eval('__walk.layers()'))) {
        if (depth > 0 || !(await reopen(ctx, screen, control))) break;
        await ctx.wait(900);
      }
      await probeOne(ctx, screen, item, {scope: 'layer', depth: depth + 1, parent: `${slug(control.label)}--`});
    }
  }
  await closeAll(ctx, screen);
  return 'opened';
}

/** Press the screen's menus, sheets and pickers (a few per screen; the same control on another screen is skipped). */
export async function crawlScreen(ctx, screen, {max = 3} = {}) {
  const list = (await ctx.eval('__walk.controls("page")')).filter(item => !ctx.covered?.(item.label));
  for (const control of pickCandidates(list, ctx.seen, {max})) {
    if (ctx.outOfTime()) return;
    try {
      await probeOne(ctx, screen, control);
    } catch (error) {
      await ctx.unreached(`${screen.id}--${slug(control.label)}`, `press "${control.label}" on #${screen.path}`,
        String(error?.message ?? error).split('\n')[0].slice(0, 160));
      await ctx.goto(screen.path);
    }
  }
}

/** Each tab of the screen that is not its current one and not a screen of its own in walk/screens.json. */
export async function crawlTabs(ctx, screen) {
  const tabs = (await ctx.eval('__walk.tabs()')).filter(tab => !tab.selected && tab.label);
  for (const tab of tabs.slice(0, 8)) {
    if (ctx.outOfTime()) return;
    if (tab.path && ctx.known(tab.path)) continue;
    const name = `${screen.id}--tab-${slug(tab.label)}`;
    try {
      await closeAll(ctx, screen);
      const clicked = await ctx.eval(`__walk.clickTab(${tab.index}, ${q(tab.label)})`);
      if (!clicked) throw new Error(`the tab "${tab.label}" was gone`);
      await ctx.wait(1_500);
      const path = stripQuery(await ctx.eval('__walk.hash()'));
      if (path !== stripQuery(screen.path) && ctx.known(path)) continue;
      await ctx.shot({screen: name, steps: `open #${screen.path}, then its tab "${tab.label}"`});
    } catch (error) {
      await ctx.unreached(name, `open #${screen.path}, then its tab "${tab.label}"`, String(error?.message ?? error).split('\n')[0].slice(0, 160));
    }
  }
  await ctx.goto(screen.path);
}
