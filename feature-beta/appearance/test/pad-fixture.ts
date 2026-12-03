import {makePadFile} from './src/features/pad/padExport';
import {readPadBackup} from './src/features/pad/padImport';

export function snapshot() {
  const note = document.querySelector<HTMLTextAreaElement>('textarea.local-pad-paper')!;
  const path = document.querySelector('svg.local-pad-ink path')?.getAttribute('d');
  const point = /^M(\d+) (\d+)h\.01$/.exec(path ?? '');
  if (!point || document.querySelectorAll('svg.local-pad-ink path').length !== 1) throw new Error('Expected one synthetic ink dot');
  const strokes = [[{x: Number(point[1]), y: Number(point[2])}]];
  const edit = {text: note.value, start: note.value.length, end: note.value.length, direction: 'none'} as const;
  return {edit, strokes, backup: makePadFile(edit, strokes, 'backup').contents, html: makePadFile(edit, strokes, 'readable').contents};
}

export async function verify(backup: string, html: string, expected: ReturnType<typeof snapshot>) {
  const reopened = await readPadBackup(new Blob([backup]));
  const parsed = new DOMParser().parseFromString(html, 'text/html');
  const policy = parsed.querySelector('meta[http-equiv=Content-Security-Policy]')?.getAttribute('content');
  return JSON.stringify(reopened) === JSON.stringify({edit: expected.edit, strokes: expected.strokes})
    && backup === expected.backup && html === expected.html
    // The parser consumes the first newline after <pre> as the HTML spec requires.
    && parsed.querySelector('pre')?.textContent === expected.edit.text
    && parsed.querySelectorAll('svg path').length === expected.strokes.length
    && policy === "default-src 'none'; style-src 'unsafe-inline'"
    && !parsed.querySelector('script, iframe, object, embed, link, base, [onload], [src], [href]');
}
