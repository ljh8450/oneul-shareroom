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
