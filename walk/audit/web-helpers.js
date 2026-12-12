// UI audit helpers (Owner, 12 Dec 2026): injected into the app's WebView over the DevTools protocol by
// scripts/ci/android-ui-audit.mjs (and into Chromium by the local harness). Defines window.__audit; plain browser JS.
(() => {
  if (window.__audit?.version === 3) return;
  const LAYER = 'dialog[open], [role=dialog], [role=alertdialog], [role=menu], [role=listbox], [popover]:popover-open, [aria-modal=true]';
  const CONTROL = 'button, [role=button], [role=menuitem], [role=option], summary, select, ' +
    'input[type=date], input[type=time], input[type=datetime-local], input[type=month], input[type=week], [aria-haspopup]';
  const shown = el => {
    if (!el.checkVisibility?.({visibilityProperty: true, opacityProperty: true})) return false;
    const r = el.getBoundingClientRect();
    return r.width > 2 && r.height > 2 && r.bottom > 0 && r.right > 0 && r.top < innerHeight + 4000;
  };
  const nameOf = el => (el.getAttribute('aria-label') || el.innerText || el.value || el.getAttribute('title') ||
    el.getAttribute('placeholder') || '').trim().replace(/\s+/g, ' ').slice(0, 80);
  const layers = () => [...document.querySelectorAll(LAYER)].filter(shown);
  const top = () => layers().at(-1) ?? null;
  const kindOf = el => {
    if (!el) return '';
    const role = el.getAttribute('role');
    if (role === 'menu' || role === 'listbox') return 'menu';
    if (role === 'alertdialog') return 'confirm';
    return 'dialog';
  };
  function controls(scope) {
    const layer = top();
    const root = scope === 'page' ? document.body : (scope === 'layer' ? layer : (layer ?? document.body));
    if (!root) return [];
    return [...root.querySelectorAll(CONTROL)].filter(shown).filter(el => !el.disabled && el.getAttribute('aria-disabled') !== 'true')
      .map((el, index) => ({index, label: nameOf(el), tag: el.localName, role: el.getAttribute('role') || '',
        type: el.type || '', popup: el.getAttribute('aria-haspopup') || '', expanded: el.getAttribute('aria-expanded') || '',
        inDock: Boolean(el.closest('nav, [role=navigation], footer')), y: Math.round(el.getBoundingClientRect().top)}));
  }
  function pick(scope, index, label) {
    const layer = top();
    const root = scope === 'page' ? document.body : (scope === 'layer' ? layer : (layer ?? document.body));
    const list = [...(root?.querySelectorAll(CONTROL) ?? [])].filter(shown).filter(el => !el.disabled);
    const byIndex = list[index];
    return byIndex && nameOf(byIndex) === label ? byIndex : list.find(el => nameOf(el) === label);
  }
  function fire(el) {
    el.scrollIntoView({block: 'center', inline: 'nearest'});
    if (el.matches('input[type=date], input[type=time], input[type=datetime-local], input[type=month], input[type=week]')) {
      el.focus();
      try { el.showPicker(); return 'picker'; } catch { el.click(); return 'click'; }
    }
    if (el.localName === 'select') { el.focus(); try { el.showPicker(); return 'picker'; } catch { el.click(); return 'click'; } }
    el.click();
    return 'click';
  }
  window.__audit = {
    version: 3,
    hash: () => location.hash,
    layers: () => layers().length,
    layer() {
      const el = top();
      if (!el) return null;
      return {kind: kindOf(el), label: nameOf(el).slice(0, 60), text: (el.innerText || '').trim().replace(/\s+/g, ' ').slice(0, 160)};
    },
    controls,
    click(scope, index, label) {
      const el = pick(scope, index, label);
      return el ? fire(el) : null;
    },
    /** Click the first control in `scope` whose name matches the regular expression source. */
    clickMatch(scope, source, flags = 'i') {
      const re = new RegExp(source, flags);
      const root = scope === 'page' ? document.body : (scope === 'layer' ? top() : (top() ?? document.body));
      const el = [...(root?.querySelectorAll(CONTROL + ', a[href]') ?? [])].filter(shown).find(item => re.test(nameOf(item)));
      if (!el) return null;
      return `${fire(el)}:${nameOf(el)}`;
    },
    /** The names of every control (and link) in the scope, for the audit's step notes. */
    names(scope = 'auto') {
      const root = scope === 'page' ? document.body : (top() ?? document.body);
      return [...root.querySelectorAll(CONTROL + ', a[href], input, textarea')].filter(shown).map(nameOf).filter(Boolean).slice(0, 60);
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
    /** Type into the first free text field of the top layer, so that closing it asks to discard changes. */
    typeFirst(text) {
      const el = top() ?? document.body;
      const field = [...el.querySelectorAll('textarea, input:not([type]), input[type=text], input[type=search]')].filter(shown)[0];
      if (!field) return null;
      field.focus();
      const proto = field.localName === 'textarea' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
      Object.getOwnPropertyDescriptor(proto, 'value').set.call(field, text);
      field.dispatchEvent(new Event('input', {bubbles: true}));
      return nameOf(field) || field.localName;
    },
    /** A repaint nudge for a WebView that painted nothing. */
    nudge() {
      document.body.style.willChange = 'transform';
      requestAnimationFrame(() => { document.body.style.willChange = ''; });
      scrollBy(0, 1); scrollBy(0, -1);
      return true;
    },
    ready: () => document.readyState === 'complete' && Boolean(document.getElementById('root')?.childElementCount),
    text: () => (document.body.innerText || '').trim().replace(/\s+/g, ' ').slice(0, 400),
  };
})();
