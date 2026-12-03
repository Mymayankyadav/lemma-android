type Result = 'saved' | 'cancelled' | 'refused' | 'failed' | 'detached';
interface SavePort {
  postMessage(message: string): void;
  onmessage: ((event: MessageEvent<string>) => void) | null;
}
type SaveWindow = Window & {lemmaPadSave?: SavePort; lemmaPadSaveGeneration?: string};
let inFlight = false;

/** Installed offline canary only. The page sends a Pad format and snapshot, never a destination. */
export async function saveLocalPad(
  format: 'backup' | 'readable', contents: string, lifetime: AbortSignal,
): Promise<Result> {
  if (lifetime.aborted) return 'detached';
  const owner = window as SaveWindow;
  const port = owner.lemmaPadSave;
  const generation = owner.lemmaPadSaveGeneration;
  if (!port || !generation || inFlight || contents.length > 1_000_000) return 'refused';
  const bytes = new TextEncoder().encode(contents);
  if (bytes.length > 1_000_000) return 'refused';
  // Match the exporter Blob's UTF-8 bytes for text containing an unpaired UTF-16 surrogate.
  const snapshot = new TextDecoder('utf-8', {ignoreBOM: true}).decode(bytes);
  const id = crypto.randomUUID().replaceAll('-', '');
  const address = location.href;
  inFlight = true;
  try {
    return await new Promise<Result>(resolve => {
      function finish(result: Result) {
        port!.onmessage = null;
        window.removeEventListener('pagehide', leave);
        window.removeEventListener('hashchange', changed);
        window.removeEventListener('popstate', changed);
        lifetime.removeEventListener('abort', leave);
        resolve(result);
      }
      function leave() { finish('detached'); }
      function changed() { if (location.href !== address) leave(); }
      port.onmessage = ({data}) => {
        if (location.href !== address) { leave(); return; }
        if (typeof data !== 'string' || !data.startsWith(id + '|')) return;
        const status = data.slice(id.length + 1);
        if (status === 'saved' || status === 'cancelled' || status === 'refused' || status === 'failed') finish(status);
      };
      window.addEventListener('pagehide', leave);
      window.addEventListener('hashchange', changed);
      window.addEventListener('popstate', changed);
      lifetime.addEventListener('abort', leave, {once: true});
      try {
        port.postMessage('1|' + generation + '|' + id + '|' + (format === 'backup' ? 'b' : 'h') + '|' + snapshot);
      } catch {
        finish('failed');
      }
    });
  } finally {
    inFlight = false;
  }
}
