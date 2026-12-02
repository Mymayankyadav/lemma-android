'use strict';

const screens = new Map(
  [...document.querySelectorAll('[data-screen]')].map((screen) => [screen.dataset.screen, screen]),
);
const tabs = document.querySelectorAll('[data-tab]');
const darkTheme = window.matchMedia('(prefers-color-scheme: dark)');
const highContrast = window.matchMedia('(prefers-contrast: more)');
let currentRoute;

function applyPreference() {
  document.documentElement.dataset.theme = darkTheme.matches ? 'graph-night' : 'graph';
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
  if (route === currentRoute) return;

  // Use the actual history entry when the back target led to this screen.
  if (link.hasAttribute('data-back') && history.state?.from === route) {
    history.back();
    return;
  }

  const previousRoute = currentRoute;
  if (link.hasAttribute('data-back')) {
    history.replaceState({ route }, '', '#' + route);
  } else {
    history.pushState({ route, from: previousRoute }, '', '#' + route);
  }
  render(route, previousRoute);
});

window.addEventListener('popstate', () => updateFromLocation(true));
window.addEventListener('hashchange', () => updateFromLocation(true));
darkTheme.addEventListener('change', applyPreference);
highContrast.addEventListener('change', applyPreference);
applyPreference();
updateFromLocation(false);
