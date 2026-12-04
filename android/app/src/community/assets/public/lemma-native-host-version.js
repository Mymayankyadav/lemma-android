// Public compatibility metadata for the existing Capacitor plugin registration.
(() => {
    if (window.top !== window || window.location.origin !== "https://localhost") return;
    if (!window.androidBridge || typeof window.androidBridge.postMessage !== "function") return;

    const headers = window.Capacitor && window.Capacitor.PluginHeaders;
    if (!Array.isArray(headers)) return;

    const matches = headers.filter(header => header && header.name === "LemmaNative");
    if (matches.length !== 1) return;

    const header = matches[0];
    if (!Array.isArray(header.methods) || !header.methods.length ||
        !Object.isExtensible(header) || Object.prototype.hasOwnProperty.call(header, "hostVersion")) return;

    Object.defineProperty(header, "hostVersion", { value: 1, enumerable: true });
})();
