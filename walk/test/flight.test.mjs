import assert from 'node:assert/strict';
import {test} from 'node:test';
import {assertBar,control} from '../flight.mjs';

test('motion walk rejects empty, black and white samples in the bar region', () => {
  assert.throws(()=>assertBar(Buffer.alloc(0)));
  for (const value of [0,255]) {
    const sample = Buffer.alloc(240*400*4 + 16,value);
    sample.writeUInt32LE(240,0);
    sample.writeUInt32LE(400,4);
    sample.writeUInt32LE(1,8);
    assert.throws(()=>assertBar(sample));
    sample.fill(255-value,16+240*330*4,16+240*345*4);
    assertBar(sample);
  }
});

test('motion walk taps the seat centre and refuses an unmeasured target', () => {
  const name = /content-desc="Page"/;
  const node = bounds => '<node content-desc="Page" bounds="'+bounds+'"/>';
  assert.deepEqual(control(node('[30,500][90,560]'),name),{x:60,y:530,top:500});
  assert.equal(control(node('[30,500][30,560]'),name),undefined);
  assert.equal(control(node('[30,500][90,560]'),/missing/),undefined);
});
