import assert from 'node:assert/strict';
import test from 'node:test';
import { pendingWrite } from '../frontend/src/shared/api/pendingWrite.ts';
import { empty, persistSketch, restoreSketch } from '../frontend/src/features/ai/sketchStorage.ts';

class Storage {
  map = new Map();
  get length() { return this.map.size; }
  key(i) { return [...this.map.keys()][i]; }
  getItem(k) { return this.map.get(k) ?? null; }
  setItem(k,v) { if(this.full) throw new Error('QuotaExceeded'); this.map.set(k,v); }
  removeItem(k) { this.map.delete(k); }
}

test('E03/E05: ambiguous writes reuse one key on re-entry, committed identical inputs are distinct', async () => {
  const storage = new Storage();
  globalThis.window = {sessionStorage:storage};
  const key = () => crypto.randomUUID();
  const send = (actor='actor-A',path='team-A',text='private words',data='abc') =>
    pendingWrite(actor,path,text,key(),new File([data],'private.txt'));
  const first = await send();
  const again = await send();
  assert.equal(first.key,again.key);
  for (const other of [await send('actor-B'),await send(undefined,'team-B'),
    await send(undefined,undefined,'changed'),await send(undefined,undefined,undefined,'abd')])
    assert.notEqual(other.key,first.key);
  assert.doesNotMatch(JSON.stringify([...storage.map]),/private|team-A|actor-A|changed/);
  again.complete();
  const next = await send();
  assert.notEqual(next.key,first.key);
  first.complete();
  assert.equal((await send()).key,next.key);
  for(const k of storage.map.keys()) storage.setItem(k,JSON.stringify({expires:Date.now()-1,key:first.key}));
  assert.notEqual((await send()).key,first.key);
  for(let i=0;i<34;i++) await send('actor-A','team-A',String(i));
  assert.equal(storage.length,32);
  storage.full = true;
  const fallback = key();
  assert.equal((await pendingWrite('a','task','new task',fallback)).key,fallback);
});

test('the open editor cannot revive its recovered key at the exact 15 minute boundary', async t => {
  const storage = new Storage();
  globalThis.window = { sessionStorage: storage };
  let now = 123456789;
  t.mock.method(Date, 'now', () => now);
  const intent = async key => (await pendingWrite('a', 'planner', 'same', key)).key;
  const first = await intent(crypto.randomUUID());
  now += 899999;
  assert.equal(await intent(first), first);
  now += 1;
  const next = await intent(first);
  assert.notEqual(next, first);
  storage.map.clear();
  storage.full = true;
  assert.equal(await intent(next), next);
  now += 900000;
  assert.notEqual(await intent(next), next);
});

test('E21: failed draft persistence, quota recovery, corruption and expiry stay local to each account', () => {
  const storage = new Storage();
  globalThis.localStorage = storage;
  const a = 'shareroom.ink.a.member.meeting';
  const b = 'shareroom.ink.b.member.meeting';
  const old = {...empty(), strokes:[[[0.25,0.25],[1,1]]]};
  const update = {...empty(), strokes:[[[0,0],[1,1]]]};
  assert.equal(persistSketch(a,old),true);
  storage.full = true;
  assert.equal(persistSketch(a,update),false);
  assert.deepEqual(restoreSketch(a),old);
  assert.deepEqual(restoreSketch(b),empty());
  storage.full = false;
  assert.equal(persistSketch(a,update),true);
  assert.deepEqual(restoreSketch(a),update);
  for(const value of ['{',JSON.stringify({sketch:old,expires:Date.now()}),
    JSON.stringify({sketch:{...old,strokes:[null]},expires:Date.now()+1000}),
    JSON.stringify({sketch:{...old,photo:'invalid'},expires:Date.now()+1000})]){
    storage.setItem(a,value);
    assert.deepEqual(restoreSketch(a),empty());
  }
  assert.equal(persistSketch(a,empty()),true);
  assert.equal(storage.length,0);
});
