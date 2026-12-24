// Node 24 · node --test scripts/chat-history.test.mjs
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { roomHistory } from '../frontend/src/features/chat/roomHistory.ts';

const signal = new AbortController().signal;
const rows = (head, count) => Array.from({ length: count }, (_, i) => ({ sequence: head - i }));

function fixture(items) {
  const state = { items, now: 0, queries: [], offline: false, legacy: false };
  const history = roomHistory(async query => {
    state.queries.push(query);
    if (state.offline) throw new Error('offline');
    const params = new URLSearchParams(query);
    const after = state.legacy ? 0 : Number(params.get('after'));
    const before = Number(params.get('cursor') || Infinity);
    const range = state.items.filter(item => after < item.sequence && item.sequence < before);
    return { items: range.slice(0, 30), nextCursor: range.length > 30 ? String(range[29].sequence) : null };
  }, () => state.now);
  return { ...history, state, get: (cursor = null) => history.read(cursor, signal) };
}

test('quiet periods back off, activity restarts fast polling, and each room starts from scratch', async () => {
  const { state, get, delay } = fixture([]);
  for (const expected of [2400, 4800, 9600, 12000, 12000]) {
    assert.deepEqual((await get()).items, []);
    assert.equal(delay(), expected);
  }
  state.items = rows(12, 2);
  assert.deepEqual((await get()).items, state.items);
  assert.equal(delay(), 2400);
  state.items.unshift({ sequence: 33 });
  assert.deepEqual((await get()).items, state.items);
  assert.equal(state.queries.at(-1), '?after=12');
  assert.equal(delay(), 2400);
  assert.deepEqual((await fixture(rows(5, 1)).get()).items, rows(5, 1));
});

test('a quiet minute permits 24s polling but active invites cap the interval at 12s', async () => {
  for (const pending of [true, false]) {
    const { state, get, delay } = fixture([{ sequence: 1, invitationStatus: pending ? 'PENDING' : null }]);
    await get();
    for (const t of [2400, 7200, 16800, 28800, 59999]) {
      state.now = t;
      await get();
    }
    assert.equal(delay(), 12000);
    state.now = 60000;
    await get();
    assert.equal(delay(), pending ? 12000 : 24000);
    state.items.unshift({ sequence: 3 });
    await get();
    assert.equal(delay(), 2400);
  }
});

test('exact page, overflow, and older history preserve the original exclusive cursor', async () => {
  const { state, get } = fixture(rows(60, 60));
  assert.equal((await get()).nextCursor, '31');
  state.items.unshift(...rows(90, 30));
  assert.deepEqual(await get(), { items: rows(90, 30), nextCursor: '61' });
  assert.deepEqual((await get('61')).items, rows(60, 30));
  state.items.unshift({ sequence: 91 });
  assert.deepEqual(await get(), { items: rows(91, 61), nextCursor: '31' });
  assert.deepEqual(state.queries, ['', '?after=60', '?cursor=61', '?after=90']);
  state.items.unshift(...rows(122, 31));
  // Follow the same older cursors useCatalog uses when a burst moves the previous boundary.
  const full = [];
  let page = await get();
  while (true) {
    full.push(...page.items);
    if (!page.nextCursor) break;
    page = await get(page.nextCursor);
  }
  assert.deepEqual(full, state.items);
  assert.deepEqual((await get()).items, state.items);
  assert.equal(state.queries.at(-1), '?after=122');
});

test('pending invitations, names and deletions reconcile without a new sequence', async () => {
  const { state, get } = fixture([{ sequence: 4, invitationStatus: 'PENDING' }, ...rows(3, 2)]);
  await get();
  state.items[0] = { sequence: 4, invitationStatus: 'REVOKED' };
  assert.deepEqual((await get()).items, state.items);
  assert.equal(state.queries.at(-1), '');
  state.items = [{ sequence: 4, name: 'updated' }, { sequence: 2 }];
  state.now = 59_999;
  await get();
  assert.equal(state.queries.at(-1), '?after=4');
  state.now++;
  assert.deepEqual((await get()).items, state.items);
  assert.equal(state.queries.at(-1), '');
});

test('recovery and returning to the window force a fresh read, legacy servers cannot duplicate rows', async () => {
  const { state, get, reset } = fixture(rows(4, 3));
  await get();
  state.legacy = true;
  assert.deepEqual((await get()).items, state.items);
  assert.equal(state.queries.at(-1), '?after=4');
  state.offline = true;
  await assert.rejects(get(), /offline/);
  state.offline = false;
  await get();
  assert.equal(state.queries.at(-1), '');
  reset();
  await get();
  assert.equal(state.queries.at(-1), '');
});

test('an aborted request does not move the cursor past an unseen message', async () => {
  const { state, read, get } = fixture(rows(12, 3));
  await get();
  const pending = new AbortController();
  state.items.unshift({ sequence: 13 });
  const result = read(null, pending.signal);
  pending.abort();
  await assert.rejects(result, { name: 'AbortError' });
  assert.deepEqual((await get()).items, state.items);
  assert.deepEqual(state.queries, ['', '?after=12', '?after=12']);
});

test('live messages follow the per-room predecessor, skip duplicates and never advance past gaps', async () => {
  const { state, push, setLive, get, delay, reset } = fixture(rows(50, 31));
  await get();
  setLive(true);
  assert.equal(delay(), 300_000);
  const first = push({ sequence: 70 }, 50);
  assert.deepEqual(first, { items: [{ sequence: 70 }, ...rows(50, 29)], nextCursor: '22' });
  assert.strictEqual(push({ sequence: 70 }, 50), first);
  assert.strictEqual(push({ sequence: 40 }, 39), first);
  assert.equal(push({ sequence: 75 }, 74), null);
  state.items.unshift({ sequence: 75 }, { sequence: 74 }, { sequence: 70 });
  state.now = 300_000;
  assert.deepEqual((await get()).items, state.items.slice(0, 30));
  assert.equal(state.queries.at(-1), '?after=70');
  state.now = 900_000;
  await get();
  assert.equal(state.queries.at(-1), '');
  setLive(false);
  assert.ok(delay() <= 24_000);
  reset();
  assert.equal(push({ sequence: 89 }, 75), null);
});

test('a push preserves explicitly loaded history and pending invitations keep their own refresh', async () => {
  const { push, setLive, get, delay } = fixture(rows(40, 40));
  await get();
  await get('11');
  setLive(true);
  const page = push({ sequence: 90, invitationStatus: 'PENDING' }, 40);
  assert.equal(page.items.length, 41);
  assert.equal(page.nextCursor, null);
  assert.ok(delay() <= 12_000);
});

test('a frame arriving before the checking render survives a stale delta or full HTTP response', async () => {
  for (const now of [300_000, 900_000]) {
    const { state, get, push, setLive } = fixture(rows(15, 3));
    await get();
    setLive(true);
    state.now = now;
    const stale = get();
    assert.equal(state.queries.at(-1), now === 300_000 ? '?after=15' : '');
    push({ sequence: 23 }, 15);
    push({ sequence: 27 }, 23);
    const expected = [{ sequence: 27 }, { sequence: 23 }, ...rows(15, 3)];
    assert.deepEqual((await stale).items, expected);
    assert.deepEqual((await get()).items, expected);
    assert.equal(state.queries.at(-1), '?after=27');
  }
});
