(() => {
    if (window.top !== window || window.location.origin !== 'https://localhost' ||
        typeof window.androidBridge?.postMessage !== 'function' ||
        Object.prototype.hasOwnProperty.call(window, 'LemmaBridgeCompatibility')) return;

    const headers = window.Capacitor?.PluginHeaders;
    const nativeHeaders = Array.isArray(headers) ? headers.filter(header => header?.name === 'LemmaNative') : [];
    const registration = nativeHeaders.length === 1 ? nativeHeaders[0] : null;
    const validVersion = value => Number.isSafeInteger(value) && value > 0;
    const bridgeVersion = Array.isArray(registration?.methods) && registration.methods.length &&
        validVersion(registration.hostVersion) ? registration.hostVersion : 0;
    const requiredBridgeVersion = window.LemmaRequiredBridgeVersion ?? 1;
    const supports = minimum => validVersion(minimum) && bridgeVersion >= minimum;
    const needsUpdate = !supports(requiredBridgeVersion);
    Object.defineProperty(window, 'LemmaBridgeCompatibility', {
        value: Object.freeze({bridgeVersion, requiredBridgeVersion, supports, needsUpdate}),
    });

    const requirement = 'data-lemma-min-bridge';
    const blocked = 'data-lemma-bridge-blocked';
    const style = document.createElement('style');
    style.textContent = `
        [${blocked}] { display: none !important; }
        .lemma-bridge-update { padding: .75rem 1rem; }
    `;
    function attachStyle() {
        // Capacitor can inject this script before the WebView creates the document head.
        if (document.head && !style.isConnected) document.head.append(style);
    }

    const notice = document.createElement('p');
    notice.className = 'lemma-bridge-update';
    notice.setAttribute('role', 'status');
    notice.textContent = 'Update the app';

    function checkFeature(element) {
        const minimum = element.getAttribute(requirement);
        element.toggleAttribute(blocked, minimum !== null && (!/^[1-9]\d*$/.test(minimum) || !supports(Number(minimum))));
    }

    function checkTree(node) {
        if (node.nodeType !== Node.ELEMENT_NODE) return;
        if (node.hasAttribute(requirement)) checkFeature(node);
        node.querySelectorAll(`[${requirement}]`).forEach(checkFeature);
    }

    function updateSettingsNotice() {
        const route = window.location.hash.slice(1).split(/[?#]/, 1)[0];
        let onSettings = false;
        try {
            onSettings = /^\/?settings\/*$/i.test(decodeURI(route));
        } catch {
            // Malformed URLs cannot open Settings.
        }
        const settings = onSettings ? document.querySelector('main#main-content') : null;
        if (!settings) notice.remove();
        else if (notice.parentNode !== settings) settings.prepend(notice);
    }

    new MutationObserver(changes => {
        attachStyle();
        for (const change of changes) {
            if (change.type === 'attributes') checkFeature(change.target);
            else change.addedNodes.forEach(checkTree);
        }
        if (needsUpdate) updateSettingsNotice();
    }).observe(document, {subtree: true, childList: true, attributes: true, attributeFilter: [requirement]});
    attachStyle();
    document.querySelectorAll(`[${requirement}]`).forEach(checkFeature);
    if (needsUpdate) {
        window.addEventListener('hashchange', updateSettingsNotice);
        window.addEventListener('popstate', updateSettingsNotice);
        updateSettingsNotice();
    }
})();
