// Expressions the signed-in walk runs in the app's own page (over the debug build's DevTools). They look things up by
// accessible name or visible text and press the control itself; they change no data and set no session.
const q = JSON.stringify;
const HELP = `
  const flat = text => (text || '').replace(/\\s+/g, ' ').trim();
  const shown = el => { const box = el.getBoundingClientRect(); return box.width > 0 && box.height > 0 && getComputedStyle(el).visibility !== 'hidden'; };
  const nameOf = el => flat(el.getAttribute('aria-label') || (el.labels && el.labels[0] && el.labels[0].innerText) || el.innerText);
  const fits = (have, wanted) => have !== '' && wanted.toLowerCase().split('|').some(text => text[0] === '~' ? have.toLowerCase().includes(text.slice(1)) : have.toLowerCase() === text);`;
const inPage = body => `(() => {${HELP}\n${body}\n})()`;

/** The page is drawn: the document is complete, fonts are settled and nothing calls itself busy. */
export const settled = inPage(`return document.readyState === 'complete' && document.fonts.status === 'loaded'
  && ![...document.querySelectorAll('[aria-busy="true"]')].some(shown) && flat(document.body.innerText).length > 40;`);
/** Bring the smallest element with this text or heading into view; false while there is none. */
export const show = text => inPage(`const found = [...document.querySelectorAll('body *')].filter(el => shown(el) && !['SCRIPT', 'STYLE', 'OPTION'].includes(el.tagName)
    && (flat(el.innerText).toLowerCase().includes(${q(text.toLowerCase())}) || flat(el.getAttribute('aria-label')).toLowerCase() === ${q(text.toLowerCase())}))
    .sort((a, b) => a.getBoundingClientRect().width * a.getBoundingClientRect().height - b.getBoundingClientRect().width * b.getBoundingClientRect().height)[0];
  if (!found) return false;
  found.scrollIntoView({block: 'center', behavior: 'instant'});
  return true;`);
/** Press the control with this accessible name; false while there is none that can be pressed. */
export const click = name => inPage(`const found = [...document.querySelectorAll('button, a[href], [role=button], [role=tab], [role=link], summary')]
    .find(el => shown(el) && !el.disabled && fits(nameOf(el), ${q(name)}));
  if (!found) return false;
  found.scrollIntoView({block: 'center', behavior: 'instant'});
  found.click();
  return true;`);
/** Choose an option of a list by its visible text, as the page's own change event. */
export const select = (label, option) => inPage(`const list = [...document.querySelectorAll('select')].find(el => nameOf(el).toLowerCase().includes(${q(label.toLowerCase())}));
  const item = list && [...list.options].find(one => flat(one.text) === ${q(option)});
  if (!item) return false;
  Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(list, item.value);
  list.dispatchEvent(new Event('change', {bubbles: true}));
  return true;`);
/** What the page says that a signed-in person must not see: a failed load, "offline", a request to sign in. */
export const complaints = inPage(`return flat(document.body.innerText).match(/[^.!?]{0,60}(couldn.t load|could not (?:be )?load|something went wrong|you.re offline|you are offline|sign in to )[^.!?]{0,60}/gi) || [];`);
export const signedIn = `Object.keys(localStorage).some(key => /^sb-.*-auth-token$/.test(key))`;
/** Beta testing (the app's one switch for waves 12 and 13) and the look, set as Settings stores them, then a fresh start. */
export const start = (mode, betaKey) => `(() => { localStorage.setItem(${q(betaKey)}, '1');
  let ui = {}; try { ui = JSON.parse(localStorage.getItem('lemma.ui')) || {}; } catch { /* first start */ }
  localStorage.setItem('lemma.ui', JSON.stringify({...ui, mode: ${q(mode)}}));
  setTimeout(() => location.reload(), 50); return true; })()`;
export const go = hash => `(() => { location.hash = ${q(hash)}; scrollTo(0, 0); return true; })()`;
