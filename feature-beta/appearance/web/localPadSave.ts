type Failure = 'cancelled' | 'refused' | 'failed' | 'detached';
type SaveResult = 'saved' | Failure;
type ReadResult = {status: 'read'; file: Blob} | {status: Failure};
type Receipt = {status: SaveResult} | {status: 'read'; file: Blob};

interface PadPort {
  postMessage(message: string): void;
  onmessage: ((event: MessageEvent<string>) => void) | null;
}
type PadWindow = Window & {lemmaPadSave?: PadPort; lemmaPadSaveGeneration?: string};
const MAX_BYTES = 1_000_000;
let inFlight = false;

/** Installed offline canary only. The page never names a file or destination. */
export async function saveLocalPad(
  format: 'backup' | 'readable', contents: string, lifetime: AbortSignal,
): Promise<SaveResult> {
  if (contents.length > MAX_BYTES) return 'refused';
  const bytes = new TextEncoder().encode(contents);
  if (bytes.length > MAX_BYTES) return 'refused';
  // Match the exporter Blob's UTF-8 bytes for text containing an unpaired UTF-16 surrogate.
  const snapshot = new TextDecoder('utf-8', {ignoreBOM: true}).decode(bytes);
  const {status} = await request(format === 'backup' ? 'b' : 'h', snapshot, lifetime);
  return status === 'read' ? 'failed' : status;
}

export async function readLocalPad(lifetime: AbortSignal): Promise<ReadResult> {
  const receipt = await request('r', '', lifetime);
  if (receipt.status === 'read') return receipt;
  return {status: receipt.status === 'saved' ? 'failed' : receipt.status};
}

async function request(kind: 'b' | 'h' | 'r', snapshot: string, lifetime: AbortSignal): Promise<Receipt> {
  if (lifetime.aborted) return {status: 'detached'};
  const owner = window as PadWindow;
  const port = owner.lemmaPadSave;
  const generation = owner.lemmaPadSaveGeneration;
  if (!port || !generation || inFlight) return {status: 'refused'};
  const id = crypto.randomUUID().replaceAll('-', '');
  const address = location.href;
  inFlight = true;
  try {
    return await new Promise<Receipt>(resolve => {
      let completed = false;
      function finish(receipt: Receipt) {
        if (completed) return;
        completed = true;
        port!.onmessage = null;
        window.removeEventListener('pagehide', leave);
        window.removeEventListener('hashchange', changed);
        window.removeEventListener('popstate', changed);
        lifetime.removeEventListener('abort', leave);
        resolve(receipt);
      }
      function leave() { finish({status: 'detached'}); }
      function changed() { if (location.href !== address) leave(); }
      port.onmessage = ({data}) => {
        if (location.href !== address) { leave(); return; }
        if (typeof data !== 'string' || !data.startsWith(id + '|')) return;
        const result = data.slice(id.length + 1);
        if (result === 'saved' || result === 'cancelled' || result === 'refused' || result === 'failed') {
          finish({status: result});
        } else if (kind === 'r' && result.startsWith('read|') && result.length <= MAX_BYTES + 5) {
          finish({status: 'read', file: new Blob([result.slice(5)], {type: 'application/json'})});
        }
      };
      window.addEventListener('pagehide', leave);
      window.addEventListener('hashchange', changed);
      window.addEventListener('popstate', changed);
      lifetime.addEventListener('abort', leave, {once: true});
      try {
        port.postMessage('1|' + generation + '|' + id + '|' + kind + '|' + snapshot);
      } catch {
        finish({status: 'failed'});
      }
    });
  } finally {
    inFlight = false;
  }
}
