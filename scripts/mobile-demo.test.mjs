import assert from 'node:assert/strict';
import test from 'node:test';
import { duration, finish, label, loadDemo, remaining, sample, seoulDay, shift, takePreparation, weekdays, weekStart } from '../frontend/src/demo/planner.ts';

test('demo dates use the Seoul day, including New Year and leap days', () => {
  const midnight = Date.parse('2027-01-01T00:00:00+09:00');
  assert.equal(seoulDay(midnight - 1), '2026-12-31');
  assert.equal(seoulDay(midnight), '2027-01-01');
  assert.equal(shift('2028-03-01', -1), '2028-02-29');
  assert.equal(shift('2026-12-31', 1), '2027-01-01');
});

test('Monday-first buttons retain their accessible dates across year boundaries and leap days', () => {
  for (const day of ['0001-01-01', '2026-12-31', '2028-02-29', '9999-12-31']) {
    const monday = weekStart(day);
    for (let index = 0; index < 7; index++) {
      const date = shift(monday, index);
      if (date) assert.equal(label(date, weekdays[(index + 1) % 7]), label(date));
    }
  }
});

test('a preparation can only be captured once even after moving, editing or completing it', () => {
  const day = '2026-12-30';
  const original = sample(day);
  const captured = takePreparation(original, day);
  assert.equal(captured.items.length, original.items.length + 1);
  const later = shift(day, 1);
  const item = captured.items.find(i => i.kind === 'prep');
  Object.assign(item, { date: later, done: true, note: '준비 완료' });
  const retried = takePreparation(captured, day);
  assert.deepEqual(retried.items.filter(i => i.kind === 'prep'), [item]);
  assert.equal(retried.items[0].note, '준비 완료');
  assert.ok(!sample(day).items.some(i => i.kind === 'prep'));
});

test('a paused demo timer stays put and completion is idempotent', () => {
  const day = '2026-12-30';
  const state = sample(day);
  const at = Date.now();
  const running = { title: '독서', task: '1', end: at + duration, remaining: duration };
  assert.equal(remaining(running, at + 3000), duration - 3000);
  assert.equal(remaining({ ...running, end: 0, remaining: 900 }, at + duration), 900);
  assert.equal(remaining(running, at + duration + 1), 0);
  const done = finish({ ...state, timer: running }, day);
  assert.equal(finish(done, day).minutes[day], 60);
  assert.equal(done.lastSession.title, '독서');
  assert.equal(state.minutes[day], 35);
});

test('unavailable or malformed tab storage falls back to synthetic data', () => {
  for (const raw of ['{', '{}', '{"items":[{"kind":"meeting"}]}', null]) {
    const old = Object.getOwnPropertyDescriptor(globalThis, 'sessionStorage');
    try {
      Object.defineProperty(globalThis, 'sessionStorage', { configurable: true, value: { getItem() { return raw; } } });
      assert.ok(loadDemo().items.some(i => i.id === 'meeting'));
    } finally {
      if (old) Object.defineProperty(globalThis, 'sessionStorage', old);
      else delete globalThis.sessionStorage;
    }
  }
});
