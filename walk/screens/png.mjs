// A tiny PNG reader for the phone walk (VP00; from Control's UI audit, lemma-android claude/android-ui-audit,
// walk/audit/png.mjs): tells a screenshot that painted nothing (one flat colour) from a real one. Handles what
// `adb screencap -p` writes: 8-bit RGB or RGBA, not interlaced. Node built-ins only.
import {inflateSync} from 'node:zlib';

export function readPng(buffer) {
  if (buffer.length < 33 || buffer.readUInt32BE(0) !== 0x89504e47) throw new Error('not a PNG');
  let offset = 8, width = 0, height = 0, depth = 0, colour = 0, interlace = 0;
  const data = [];
  while (offset + 8 <= buffer.length) {
    const length = buffer.readUInt32BE(offset);
    const type = buffer.toString('latin1', offset + 4, offset + 8);
    const body = buffer.subarray(offset + 8, offset + 8 + length);
    if (type === 'IHDR') {
      width = body.readUInt32BE(0); height = body.readUInt32BE(4); depth = body[8]; colour = body[9]; interlace = body[12];
    } else if (type === 'IDAT') data.push(body);
    else if (type === 'IEND') break;
    offset += 12 + length;
  }
  if (depth !== 8 || interlace !== 0 || (colour !== 2 && colour !== 6)) throw new Error(`unsupported PNG (depth ${depth}, colour ${colour})`);
  const bpp = colour === 6 ? 4 : 3;
  const stride = width * bpp;
  const raw = inflateSync(Buffer.concat(data));
  const pixels = Buffer.alloc(stride * height);
  for (let y = 0; y < height; y += 1) {
    const filter = raw[y * (stride + 1)];
    const line = raw.subarray(y * (stride + 1) + 1, (y + 1) * (stride + 1));
    const out = pixels.subarray(y * stride, (y + 1) * stride);
    const up = y ? pixels.subarray((y - 1) * stride, y * stride) : null;
    for (let x = 0; x < stride; x += 1) {
      const a = x >= bpp ? out[x - bpp] : 0, b = up ? up[x] : 0, c = up && x >= bpp ? up[x - bpp] : 0;
      let predictor = 0;
      if (filter === 1) predictor = a;
      else if (filter === 2) predictor = b;
      else if (filter === 3) predictor = (a + b) >> 1;
      else if (filter === 4) {
        const p = a + b - c, pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        predictor = pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
      }
      out[x] = (line[x] + predictor) & 255;
    }
  }
  return {width, height, bpp, pixels};
}

/**
 * How flat the screenshot is, over the middle of the screen (away from the status bar, the dock and the navigation
 * bar): the share of sampled pixels with the most common colour, that colour as #rrggbb, and how many different colours
 * there are. A screen that painted nothing has one or two colours (a page background and a border); even a nearly empty
 * screen with a little text has dozens of anti-aliased ones.
 */
export function flatness(buffer) {
  const {width, height, bpp, pixels} = readPng(buffer);
  const counts = new Map();
  let total = 0;
  for (let y = Math.round(height * 0.08); y < Math.round(height * 0.85); y += 3) {
    for (let x = 0; x < width; x += 3) {
      const at = (y * width + x) * bpp;
      const key = (pixels[at] << 16) | (pixels[at + 1] << 8) | pixels[at + 2];
      counts.set(key, (counts.get(key) ?? 0) + 1);
      total += 1;
    }
  }
  let best = 0, colour = 0;
  for (const [key, count] of counts) if (count > best) { best = count; colour = key; }
  const share = total ? best / total : 1;
  return {share, colour: `#${colour.toString(16).padStart(6, '0')}`, colours: counts.size, blank: share >= 0.975 && counts.size < 8};
}

/**
 * How flat one rectangle of the screenshot is (a tab's thumbnail, the page under a sheet): the same measure as
 * flatness(), over `box` = [left, top, right, bottom] in pixels, clipped to the screen, sampled every 2 pixels. A
 * rectangle smaller than 8 x 8 pixels is `unread`, not blank.
 */
export function regionFlatness(buffer, box) {
  const {width, height, bpp, pixels} = readPng(buffer);
  const [left, top, right, bottom] = [Math.max(0, Math.round(box[0])), Math.max(0, Math.round(box[1])),
    Math.min(width, Math.round(box[2])), Math.min(height, Math.round(box[3]))];
  if (right - left < 8 || bottom - top < 8) return {share: 1, colour: '#000000', colours: 0, blank: false, unread: true};
  const counts = new Map();
  let total = 0;
  for (let y = top; y < bottom; y += 2) {
    for (let x = left; x < right; x += 2) {
      const at = (y * width + x) * bpp;
      const key = (pixels[at] << 16) | (pixels[at + 1] << 8) | pixels[at + 2];
      counts.set(key, (counts.get(key) ?? 0) + 1);
      total += 1;
    }
  }
  let best = 0, colour = 0;
  for (const [key, count] of counts) if (count > best) { best = count; colour = key; }
  const share = total ? best / total : 1;
  return {share, colour: `#${colour.toString(16).padStart(6, '0')}`, colours: counts.size, blank: share >= 0.975 && counts.size < 8,
    unread: false};
}
