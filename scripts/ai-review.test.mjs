import assert from 'node:assert/strict';
import test from 'node:test';
import { exceedsAiLimit, pollVisible } from '../frontend/src/features/ai/aiReview.ts';

test('AI memo and transcript count Unicode code points without splitting emoji', () => {
  const memo='가'.repeat(11999)+'😀';
  assert.equal(memo.length,12001);
  assert.equal(Buffer.byteLength(memo),36001);
  assert.equal(exceedsAiLimit(memo),false);
  assert.equal(exceedsAiLimit(memo+'\n'),true);
  assert.equal(exceedsAiLimit('가\n'.repeat(4000)),false);
  assert.equal(exceedsAiLimit('가'.repeat(11999)+'\ud800'),true);
});

test('slow status reads never overlap, resume once and discard aborted results', async t => {
  const timers=new Map(), pending=[], applied=[];
  globalThis.window={
    setTimeout(callback,delay) { timers.set(callback,delay); return callback; },
    clearTimeout(callback) { timers.delete(callback); }
  };
  globalThis.document=Object.assign(new EventTarget(),{hidden:false});
  t.after(()=>{ delete globalThis.window; delete globalThis.document; });
  const visibility=hidden=>{
    document.hidden=hidden;
    document.dispatchEvent(new Event('visibilitychange'));
  };
  const settle=async response=>{
    pending.shift()(response);
    await new Promise(resolve=>setImmediate(resolve));
  };
  const advance=()=>{
    const [callback]=timers.keys();
    timers.delete(callback);
    callback();
  };
  const stop=pollVisible(1000, async signal=>{
    const result=await new Promise(resolve=>pending.push(resolve));
    if (!signal.aborted) applied.push(result);
  },assert.fail);
  visibility(false);
  assert.equal(pending.length,1);
  assert.equal(timers.size,0);
  visibility(true);
  visibility(false);
  assert.equal(pending.length,1);
  await settle('late');
  assert.deepEqual([...timers.values()],[0]);
  advance();
  await settle('current');
  assert.deepEqual([...timers.values()],[1000]);
  advance();
  stop();
  await settle('revoked');
  visibility(false);
  assert.deepEqual(applied,['current']);
  assert.equal(timers.size,0);
  assert.equal(pending.length,0);
});
