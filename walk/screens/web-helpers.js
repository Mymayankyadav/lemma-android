// Phone walk screens (VP00, 12 Dec 2026): helpers the walk (scripts/ci/phone-walk.mjs) injects into the app's WebView
// over the DevTools protocol. Defines window.__walk; plain browser JavaScript, no imports. Built on Control's UI audit
// helpers (lemma-android claude/android-ui-audit, walk/audit/web-helpers.js) and core's v12 rules (measureV12 in
// tests/e2e/helpers/v12-audit.ts), so a finding here reads the same as one from core's audit.
(() => {
  if (window.__walk?.version === 1) return;
  const LAYER = 'dialog[open], [role=dialog], [role=alertdialog], [role=menu], [role=listbox], [popover]:popover-open, ' +
    '[aria-modal=true]';
  const CONTROL = 'button, [role=button], [role=menuitem], [role=menuitemradio], [role=menuitemcheckbox], [role=option], ' +
    '[role=tab], [role=switch], summary, select, input[type=date], input[type=time], input[type=datetime-local], ' +
    'input[type=month], input[type=week], [aria-haspopup]';
  const LINK = 'a[href], [role=link]';
  const INTERACTIVE = 'button, a[href], input:not([type="hidden"]), select, textarea, summary, [role="button"], ' +
    '[role="link"], [role="tab"], [role="switch"], [role="checkbox"], [role="radio"], [role="option"], [role="menuitem"], ' +
    '[role="slider"]';
  const drawn = el => !el.closest('[inert], [hidden]') &&
    Boolean(el.checkVisibility?.({visibilityProperty: true, opacityProperty: true}) ?? el.getClientRects().length);
  const shown = el => {
    if (!drawn(el) || el.closest('[aria-hidden="true"]')) return false;
    const r = el.getBoundingClientRect();
    return r.width > 2 && r.height > 2 && r.bottom > 0 && r.right > 0 && r.top < innerHeight + 4000;
  };
  const clean = text => String(text ?? '').trim().replace(/\s+/g, ' ');
  const nameOf = el => clean(el.getAttribute('aria-label') ||
    (el.getAttribute('aria-labelledby') || '').split(/\s+/).map(id => document.getElementById(id)?.textContent ?? '').join(' ') ||
    el.innerText || el.value || el.getAttribute('title') || el.getAttribute('placeholder') ||
    el.querySelector('img[alt]')?.getAttribute('alt') || '').slice(0, 80);
  const describe = el => {
    const label = clean(el.getAttribute('aria-label') ?? el.textContent).slice(0, 40);
    const classes = typeof el.className === 'string' ? el.className.trim().split(/\s+/).filter(Boolean).slice(0, 2) : [];
    return `${el.localName}${el.id ? `#${el.id}` : ''}${classes.map(name => `.${name}`).join('')}${label ? ` "${label}"` : ''}`;
  };
  const layers = () => [...document.querySelectorAll(LAYER)].filter(shown);
  const top = () => layers().at(-1) ?? null;
  const rootOf = scope => scope === 'page' ? document.body : scope === 'layer' ? top() : top() ?? document.body;
  const kindOf = el => {
    const role = el?.getAttribute('role');
    if (role === 'menu' || role === 'listbox') return 'menu';
    if (role === 'alertdialog') return 'confirm';
    return el ? 'dialog' : '';
  };
  const usable = el => shown(el) && !el.disabled && el.getAttribute('aria-disabled') !== 'true';
  const list = (scope, selector = CONTROL) => [...(rootOf(scope)?.querySelectorAll(selector) ?? [])].filter(usable);
  /** The route a link opens, with its query: the path of its hash (#/money/accounts/3?tab=x) or of its own address. */
  const linkPath = el => {
    const href = el.getAttribute('href') ?? '';
    if (href.startsWith('#')) return decodeURI(href.slice(1));
    try {
      const url = new URL(href, location.href);
      return url.origin === location.origin && url.hash.startsWith('#/') ? decodeURI(url.hash.slice(1)) : '';
    } catch {
      return '';
    }
  };
  const pathOnly = path => String(path).split('?')[0];
  const textRe = source => new RegExp(source, 'i');
  /** Press a control as a finger would; a date, time or select field opens its picker instead. */
  function fire(el) {
    el.scrollIntoView({block: 'center', inline: 'nearest'});
    if (el.matches('input[type=date], input[type=time], input[type=datetime-local], input[type=month], input[type=week], select')) {
      el.focus();
      try {
        el.showPicker();
        return 'picker';
      } catch {
        el.click();
        return 'click';
      }
    }
    el.click();
    return 'click';
  }
  /** The element the page scrolls: the top layer's or the page's tallest scrolling box. */
  function scroller() {
    const root = top() ?? document.body;
    const boxes = [...root.querySelectorAll('*')].filter(el => {
      if (el.scrollHeight - el.clientHeight < 40 || !shown(el)) return false;
      const overflow = getComputedStyle(el).overflowY;
      return overflow === 'auto' || overflow === 'scroll';
    }).sort((a, b) => b.clientHeight - a.clientHeight);
    return boxes[0] ?? document.scrollingElement ?? document.documentElement;
  }
  const luminance = colour => {
    const parts = /rgba?\(([^)]+)\)/.exec(colour)?.[1].split(',').map(Number);
    if (!parts || (parts.length > 3 && parts[3] === 0)) return undefined;
    const [r, g, b] = parts.slice(0, 3).map(value => {
      const c = value / 255;
      return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };

  /**
   * Two controls drawn over each other, neither inside the other: one of them cannot be pressed. A menu or popover over
   * the page covers the controls under it on purpose, so only controls of one layer can clash. `targets` are
   * {el, box} with the box a DOMRect; returns the clashing pairs.
   */
  function overlaps(targets) {
    const pairs = [];
    for (let i = 0; i < targets.length && i < 250; i += 1) {
      for (let j = i + 1; j < targets.length && j < 250; j += 1) {
        const [a, b] = [targets[i], targets[j]];
        if (a.el.contains(b.el) || b.el.contains(a.el)) continue;
        if (a.el.closest(LAYER) !== b.el.closest(LAYER)) continue;
        const w = Math.min(a.box.right, b.box.right) - Math.max(a.box.left, b.box.left);
        const h = Math.min(a.box.bottom, b.box.bottom) - Math.max(a.box.top, b.box.top);
        if (w <= 0 || h <= 0) continue;
        const smaller = Math.min(a.box.width * a.box.height, b.box.width * b.box.height);
        if (smaller > 0 && (w * h) / smaller > 0.4) pairs.push([a, b]);
      }
    }
    return pairs;
  }

  /**
   * The v12 rules of core's measureV12 (44 px targets, 12 px text, 16 px maths, one bar, bar height, 22 px bar icons,
   * the hub's name, the mark) and the layout rules the walk adds: the page wider than the screen, a control cut off at
   * the screen's edge, a control with no name, a broken picture, two controls on top of each other, and a background
   * that does not follow day or night. Findings are grouped by rule, each with a few examples.
   */
  function measure() {
    const findings = [];
    const add = (rule, el, detail) => findings.push({rule, element: typeof el === 'string' ? el : describe(el), detail});
    const wide = innerWidth >= 900;
    const modal = [...document.querySelectorAll('dialog[open], [role="dialog"][aria-modal="true"]')].findLast(shown);
    const root = modal ?? document.body;
    const targets = [];
    for (const el of root.querySelectorAll(INTERACTIVE)) {
      if (!shown(el)) continue;
      const target = el.matches('input[type="checkbox"], input[type="radio"]') ? el.closest('label') ?? el : el;
      const box = target.getBoundingClientRect();
      let {width, height} = box;
      if (width <= 2 || height <= 2) continue;
      for (const pseudo of ['::before', '::after']) {
        const extra = getComputedStyle(target, pseudo);
        if (extra.content === 'none' || extra.content === 'normal' || extra.position !== 'absolute' || extra.display === 'none') continue;
        width = Math.max(width, parseFloat(extra.width) || 0);
        height = Math.max(height, parseFloat(extra.height) || 0);
      }
      const style = getComputedStyle(target);
      const inText = style.display === 'inline' && target.parentElement &&
        clean(target.parentElement.textContent) !== clean(target.textContent);
      if (!inText && (width < 43.5 || height < 43.5)) add('target-44', el, `${Math.round(width)}x${Math.round(height)}`);
      if (!nameOf(el) && !el.matches('input, select, textarea')) add('unnamed-control', el, 'no accessible name');
      if (box.right > innerWidth + 1 || box.left < -1) {
        let clipped = false;
        for (let parent = el.parentElement; parent && parent !== document.body; parent = parent.parentElement) {
          if (/(auto|scroll|hidden)/.test(getComputedStyle(parent).overflowX)) { clipped = true; break; }
        }
        if (!clipped) add('cut-off', el, `spans x ${Math.round(box.left)} to ${Math.round(box.right)} on a ${innerWidth} px screen`);
      }
      if (!inText && box.bottom > 0 && box.top < innerHeight) targets.push({el, box});
    }
    for (const [a, b] of overlaps(targets)) add('overlap', a.el, `under or over ${describe(b.el)}`);
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    const small = new Set();
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      const parent = node.parentElement;
      if (!parent || !clean(node.textContent) || small.has(parent) || parent.closest('.katex, script, style, noscript')) continue;
      if (!shown(parent)) continue;
      const size = parseFloat(getComputedStyle(parent).fontSize);
      if (size < 11.95) {
        small.add(parent);
        add('text-12', parent, `${size}px`);
      }
    }
    for (const maths of root.querySelectorAll('.katex')) {
      if (!shown(maths) || maths.parentElement?.closest('.katex')) continue;
      const size = parseFloat(getComputedStyle(maths).fontSize);
      if (size < 15.95) add('maths-16', maths, `${size}px`);
    }
    const bars = [...document.querySelectorAll('header.v12-appbar')].filter(bar => shown(bar) && !bar.closest('.v8-kit-panel'));
    if (document.documentElement.hasAttribute('data-v12') && !modal && bars.length !== 1) {
      add('one-bar', bars.map(describe).join(' | ') || 'none', `${bars.length} bars`);
    }
    for (const bar of [...bars, ...[...document.querySelectorAll('.v12-sheet-head')].filter(shown)]) {
      const height = Math.round(bar.getBoundingClientRect().height);
      if (bar.matches('header.v12-appbar') && height !== (wide ? 64 : 56)) add('bar-height', bar, `${height}px`);
      for (const icon of bar.querySelectorAll('svg')) {
        if (!drawn(icon) || icon.closest('.v12-mark')) continue;
        const width = Math.round(icon.getBoundingClientRect().width);
        if (width !== 22) add('icon-22', icon.closest('button, a') ?? icon, `${width}px`);
      }
    }
    for (const bar of bars.filter(item => item.getAttribute('data-tier') === 'hub')) {
      const title = clean(bar.querySelector('.v12-title')?.textContent);
      if (!['Today', 'Study', 'Calendar', 'Life', 'Progress'].includes(title)) add('hub-name', bar, title || 'no title');
    }
    const hub = bars.some(bar => bar.getAttribute('data-tier') === 'hub');
    const marks = [...document.querySelectorAll('.v12-mark, .v7-brand-mark, .v7-wordmark, .v7-signin-mark')]
      .filter(mark => drawn(mark) && !mark.closest('.v8-kit-panel'));
    const barMarks = marks.filter(mark => mark.closest('header.v12-appbar'));
    const railMarks = marks.filter(mark => mark.closest('.v12-rail'));
    if (document.documentElement.hasAttribute('data-v12')) {
      if (!wide && barMarks.length !== (hub ? 1 : 0)) add('mark', `${bars[0]?.getAttribute('data-tier') ?? 'no'} bar`, `${barMarks.length} marks in the bar`);
      if (wide && barMarks.length) add('mark', 'wide bar', `${barMarks.length} marks in the bar`);
      for (const mark of marks.filter(item => !barMarks.includes(item) && !railMarks.includes(item) &&
        !item.closest('.v7-welcome, .v12-lockup-page'))) add('mark', mark, 'a mark outside the bar and rail');
    }
    const across = document.documentElement.scrollWidth;
    if (across > innerWidth + 1) add('overflow-x', 'page', `the page is ${across} px wide on a ${innerWidth} px screen`);
    for (const img of document.querySelectorAll('img')) {
      if (shown(img) && img.complete && img.naturalWidth === 0 && img.getAttribute('src')) add('broken-image', img, img.getAttribute('src').slice(0, 80));
    }
    const dark = matchMedia('(prefers-color-scheme: dark)').matches;
    const ground = [modal, document.querySelector('#root > *'), document.body, document.documentElement]
      .filter(Boolean).map(el => luminance(getComputedStyle(el).backgroundColor)).find(value => value !== undefined);
    if (ground !== undefined && (dark ? ground > 0.4 : ground < 0.1)) {
      add(dark ? 'night-background' : 'day-background', modal ?? 'page', `background luminance ${ground.toFixed(2)} ${dark ? 'at night' : 'by day'}`);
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

  window.__walk = {
    version: 1,
    hash: () => location.hash,
    route: () => decodeURI(location.hash.replace(/^#/, '') || '/').split('?')[0],
    layers: () => layers().length,
    layer() {
      const el = top();
      if (!el) return null;
      return {kind: kindOf(el), label: nameOf(el).slice(0, 60), text: clean(el.innerText).slice(0, 160)};
    },
    controls(scope = 'auto') {
      return list(scope).map((el, index) => ({index, label: nameOf(el), tag: el.localName, role: el.getAttribute('role') || '',
        type: el.type || '', popup: el.getAttribute('aria-haspopup') || '', expanded: el.getAttribute('aria-expanded') || '',
        inNav: Boolean(el.closest('nav, [role=navigation], footer')), y: Math.round(el.getBoundingClientRect().top)}));
    },
    click(scope, index, label) {
      const items = list(scope);
      const el = items[index] && nameOf(items[index]) === label ? items[index] : items.find(item => nameOf(item) === label);
      return el ? fire(el) : null;
    },
    /** Press the first control or link in `scope` whose name matches the regular expression source. */
    clickMatch(scope, source, flags = 'i') {
      const re = new RegExp(source, flags);
      const el = list(scope, `${CONTROL}, ${LINK}`).find(item => re.test(nameOf(item)));
      return el ? `${fire(el)}:${nameOf(el)}` : null;
    },
    /** Follow the nth (from 1) different route (in the top layer, else the page) that matches the regular expression
     *  source; the route is matched with its query. Returns the route, or null when there is no such link. */
    follow(source, nth = 1) {
      const re = new RegExp(source);
      const seen = [];
      for (const item of list('auto', 'a[href]')) {
        const path = linkPath(item);
        if (!re.test(path) || seen.includes(path)) continue;
        seen.push(path);
        if (seen.length === nth) {
          fire(item);
          return path;
        }
      }
      return null;
    },
    links: () => [...new Set(list('auto', 'a[href]').map(linkPath).filter(Boolean))].slice(0, 80),
    /** Press the first usable element (top layer, else the page) that matches a CSS selector. */
    press(selector) {
      const el = list('auto', selector)[0] ?? list('page', selector)[0];
      return el ? `${fire(el)}:${nameOf(el) || describe(el)}` : null;
    },
    /** Scroll the first element whose text matches the regular expression source into view (the page under any layer). */
    show(source) {
      const re = textRe(source);
      const el = [...document.querySelectorAll('h1, h2, h3, h4, p, li, a, button, section, article, span')]
        .find(item => shown(item) && re.test(clean(item.textContent)));
      if (!el) return null;
      el.scrollIntoView({block: 'center'});
      return describe(el);
    },
    /** Set parameters of the current route's query (k=v&k2=v2) and keep the rest. */
    query(text) {
      const path = pathOnly(decodeURI(location.hash.replace(/^#/, '') || '/'));
      const params = new URLSearchParams(decodeURI(location.hash).split('?')[1] ?? '');
      for (const [name, value] of new URLSearchParams(text)) params.set(name, value);
      const search = params.toString();
      location.hash = `#${path}${search ? `?${search}` : ''}`;
      return `${path}${search ? `?${search}` : ''}`;
    },
    names(scope = 'auto') {
      return list(scope, `${CONTROL}, ${LINK}, input, textarea`).map(nameOf).filter(Boolean).slice(0, 60);
    },
    /** The screen's tabs: [role=tab] and the links of a [role=tablist]. */
    tabs() {
      return list('auto', '[role=tab], [role=tablist] a[href]').map((el, index) => ({index, label: nameOf(el),
        selected: el.getAttribute('aria-selected') === 'true' || el.getAttribute('aria-current') === 'page',
        path: el.localName === 'a' ? linkPath(el) : ''}));
    },
    clickTab(index, label) {
      const items = list('auto', '[role=tab], [role=tablist] a[href]');
      const el = items[index] && nameOf(items[index]) === label ? items[index] : items.find(item => nameOf(item) === label);
      return el ? fire(el) : null;
    },
    closeTop() {
      const el = top();
      if (!el) return null;
      const close = [...el.querySelectorAll('button, [role=button]')].filter(shown)
        .find(item => /^(close|cancel|done|dismiss|not now|keep editing|no|back|×|x|close .*|cancel .*)$/i.test(nameOf(item)));
      if (!close) return null;
      close.click();
      return nameOf(close);
    },
    /** Type into the first free text field of the top layer (else the page), as the app's own input handlers see it. */
    typeFirst(text) {
      const root = top() ?? document.body;
      const field = [...root.querySelectorAll('textarea, input:not([type]), input[type=text], input[type=search], ' +
        'input[type=url], input[type=email], input[type=number]')].filter(usable)[0];
      if (!field) return null;
      field.focus();
      const proto = field.localName === 'textarea' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
      Object.getOwnPropertyDescriptor(proto, 'value').set.call(field, text);
      field.dispatchEvent(new Event('input', {bubbles: true}));
      field.dispatchEvent(new Event('change', {bubbles: true}));
      return nameOf(field) || field.localName;
    },
    /** Scroll the top layer or the page: "bottom", "top" or "down" (one screen). */
    scroll(where) {
      const el = scroller();
      const before = el.scrollTop;
      if (where === 'top') el.scrollTop = 0;
      else if (where === 'bottom') el.scrollTop = el.scrollHeight;
      else el.scrollTop += Math.round(el.clientHeight * 0.8);
      return `${describe(el)} from ${Math.round(before)} to ${Math.round(el.scrollTop)} of ${el.scrollHeight}`;
    },
    /** A repaint nudge for a WebView that painted nothing. */
    nudge() {
      document.body.style.willChange = 'transform';
      requestAnimationFrame(() => { document.body.style.willChange = ''; });
      scrollBy(0, 1);
      scrollBy(0, -1);
      return true;
    },
    ready: () => document.readyState === 'complete' && Boolean(document.getElementById('root')?.childElementCount),
    text: () => clean(document.body.innerText).slice(0, 400),
    /** What the screen shows now, briefly, for the walk's notes. */
    state() {
      const bar = document.querySelector('header.v12-appbar');
      const layer = top();
      const busy = [...document.querySelectorAll('[aria-busy="true"], .v7-skeleton, [data-loading]')].some(shown);
      return {route: decodeURI(location.hash.replace(/^#/, '') || '/'), search: location.search,
        v12: document.documentElement.hasAttribute('data-v12'), title: clean(bar?.querySelector('.v12-title')?.textContent),
        tier: bar?.getAttribute('data-tier') || '', layer: layer ? `${kindOf(layer)}: ${nameOf(layer).slice(0, 50)}` : '',
        loading: busy, width: innerWidth, height: innerHeight, dark: matchMedia('(prefers-color-scheme: dark)').matches};
    },
    measure,
    overlaps,
  };
})();
