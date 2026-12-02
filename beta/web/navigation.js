'use strict';

const screens = new Map(
  [...document.querySelectorAll('[data-screen]')].map((screen) => [screen.dataset.screen, screen]),
);
const tabs = document.querySelectorAll('[data-tab]');
const darkTheme = window.matchMedia('(prefers-color-scheme: dark)');
const highContrast = window.matchMedia('(prefers-contrast: more)');
let currentRoute;
let traversingBack = false;
let nativeScheme;
const parents = new Map([
  ['life', 'today'],
  ['activity', 'life'],
  ['activity/library-workshop', 'activity'],
]);

function applyPreference() {
  const dark = nativeScheme === undefined ? darkTheme.matches : nativeScheme === 'dark';
  document.documentElement.dataset.theme = dark ? 'graph-night' : 'graph';
  if (nativeScheme !== undefined) document.documentElement.style.colorScheme = nativeScheme;
  if (highContrast.matches) {
    document.documentElement.dataset.contrast = 'high';
  } else {
    delete document.documentElement.dataset.contrast;
  }
}

function render(route, restoreFrom) {
  currentRoute = route;
  for (const [name, screen] of screens) screen.hidden = name !== route;

  const section = screens.get(route);
  const heading = section.querySelector('h1');
  document.title = heading.textContent + ' · Lemma';
  const tabRoute = route === 'today' ? 'today' : 'life';
  for (const tab of tabs) {
    if (tab.dataset.tab === tabRoute) {
      tab.setAttribute('aria-current', route === tabRoute ? 'page' : 'location');
    } else {
      tab.removeAttribute('aria-current');
    }
  }

  if (restoreFrom !== undefined) {
    window.scrollTo(0, 0);
    const previousLink = [...section.querySelectorAll('a[href]:not([data-back])')]
      .find((link) => link.hash === '#' + restoreFrom);
    (previousLink ?? heading).focus({ preventScroll: true });
  }
}

function updateFromLocation(moveFocus) {
  const fragment = location.hash.slice(1);
  const route = screens.has(fragment) ? fragment : 'today';
  if (fragment !== route || history.state?.route !== route) {
    history.replaceState({ route }, '', '#' + route);
  }
  if (route !== currentRoute) render(route, moveFocus ? currentRoute : undefined);
}

document.addEventListener('click', (event) => {
  const link = event.target.closest('a[href^="#"]');
  if (!link || event.defaultPrevented || event.button !== 0
    || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;

  const route = link.hash.slice(1);
  if (!screens.has(route)) return;
  event.preventDefault();
  if (route === currentRoute || traversingBack) return;

  if (link.hasAttribute('data-back')) {
    backTo(route);
    return;
  }

  const previousRoute = currentRoute;
  // Today is the native exit root, even if WebView has older nested entries.
  history.pushState({ route, from: previousRoute }, '', '#' + route);
  render(route, previousRoute);
});

function backTo(route) {
  if (traversingBack) return;
  if (history.state?.from === route) {
    traversingBack = true;
    history.back();
    return;
  }
  // Direct links and dock jumps may have no matching predecessor.
  const previousRoute = currentRoute;
  history.replaceState({ route }, '', '#' + route);
  render(route, previousRoute);
}

// Called by the Canary's native Back handler. Do not ask WebView to pop blindly.
window.lemmaCanaryBack = () => {
  const parent = parents.get(currentRoute);
  if (!parent) return false;
  backTo(parent);
  return true;
};

window.addEventListener('popstate', () => {
  traversingBack = false;
  updateFromLocation(true);
});
window.addEventListener('hashchange', () => updateFromLocation(true));
window.lemmaCanarySetTheme = (scheme) => {
  if (scheme !== 'light' && scheme !== 'dark') return;
  nativeScheme = scheme;
  applyPreference();
};
darkTheme.addEventListener('change', applyPreference);
highContrast.addEventListener('change', applyPreference);
applyPreference();
updateFromLocation(false);
