import test from 'node:test';
import assert from 'node:assert/strict';
import {sample,checkReturn,noProbe} from '../running-page.mjs';

test('the running-page check rejects reload, stale clock, lost draft and scroll', () => {
  const document = 'Started 2300 · Seconds 5 Scroll 210 red green blue';
  const before = sample(document);
  const after = sample(document.replace('Seconds 5','Seconds 15'));
  checkReturn(before,after);
  assert.equal(sample(document.replace('green','grey')),null);
  for (const change of [{start:'2301'},{seconds:14},{scroll:213}]) {
    assert.throws(() => checkReturn(before,{...after,...change}));
  }
});
test('raw capture is inspected in memory and even one probe pixel fails', () => {
  for (const header of [12,16]) {
    const image = Buffer.alloc(header + 8);
    image.writeUInt32LE(1,0);
    image.writeUInt32LE(2,4);
    image.writeUInt32LE(1,8);
    noProbe(image);
    image.set([251,23,237],header+4);
    assert.throws(() => noProbe(image));
  }
  assert.throws(() => noProbe(Buffer.alloc(4)));
});
