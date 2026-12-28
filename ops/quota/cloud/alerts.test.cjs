'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.join(__dirname, 'alerts.gs'), 'utf8');
const evaluate = vm.runInNewContext(source + '\nevaluateQuota');
const H = 3600000, D = 24 * H, Q = H / 4, MB = 1000000;
const start = Date.UTC(2026, 11, 1), end = Date.UTC(2027, 0, 1);
const sample = (bytes, at = start) => ({start, end, at, bytes});
const add = (prev, bytes, at = start, lag = 0) => evaluate(prev, sample(bytes, at), at + lag);

test('threshold boundaries in decimal GB and identical hourly polls', () => {
  let prev;
  const thresholds = [[3500, 'watch'], [4000, 'warning'], [4250, 'urgent'],
    [4500, 'danger'], [5000, 'exhausted']];
  let i = 0;
  for (const [mb, expected] of thresholds) {
    const below = add(prev, mb * MB - 1, start + i++);
    assert.equal(below.notify, null);
    const hit = add(below.state, mb * MB, start + i++);
    assert.equal(hit.notify, 'escalation');
    assert.equal(hit.level, expected);
    assert.equal(hit.remainingBytes, (5000 - mb) * MB);
    const again = add(hit.state, mb * MB, hit.at);
    assert.equal(again.notify, null);
    prev = again.state;
  }
  assert.equal(add(prev, 5470 * MB, start + H).remainingBytes, 0);
  assert.equal(add(null, 3414 * MB).remainingBytes, 1586 * MB);
});

test('rolling day greater than 145 MB, recovery and projection boundaries', () => {
  const first = add(null, 0);
  const line = add(first.state, 145 * MB, start + D);
  assert.equal(line.dailyBytes, 145 * MB);
  assert.equal(line.level, 'normal');
  const high = add(line.state, 290 * MB + 1, start + 2 * D);
  assert.ok(high.reasons.includes('rate-over-145MB'));
  assert.equal(high.notify, 'escalation');
  assert.equal(add(high.state, high.usedBytes, start + 3 * D).notify, 'recovery');
  const fast = add(first.state, 200 * MB, start + D);
  assert.equal(fast.projectedBytes, 6200 * MB);
  assert.equal(fast.exhaustAt, start + 25 * D);
  assert.equal(fast.level, 'watch');
  assert.equal(add(fast.state, 400 * MB, start + 2 * D).notify, null);
  const late = add(null, 4600 * MB, end - 4 * D);
  assert.equal(add(late.state, 4700 * MB, end - 3 * D).exhaustAt, end);
});

test('urgent at exactly 48h, but only if before the end of the cycle', () => {
  const prev = add(null, 500 * MB).state;
  const at = start + D;
  assert.equal(add(prev, 2000 * MB - 1, at).level, 'watch');
  assert.equal(add(prev, 2000 * MB, at).level, 'urgent');
  const late = add(null, 500 * MB, end - D - H);
  assert.equal(add(late.state, 2000 * MB, end - H).exhaustAt, null);
});

test('short burst preempts the daily projection, even without daily history', () => {
  let prev = add(null, 200 * MB).state;
  const spike = add(prev, 3400 * MB, start + 6 * H);
  assert.equal(spike.exhaustAt, start + 9 * H);
  assert.equal(spike.level, 'urgent');
  assert.equal(spike.projectedBytes, null);
  assert.equal(add(prev, 3400 * MB, start + H - 1).level, 'normal');
  prev = add(null, 100 * MB).state;
  prev = add(prev, 200 * MB, start + 22 * H).state;
  const both = add(prev, 1200 * MB, start + D);
  assert.equal(both.projectedBytes, 34200 * MB);
  assert.equal(both.exhaustAt, start + D + 27360000);
  assert.ok(both.reasons.includes('near-term-limit'));
});

test('hourly revisions and repeats are not new time buckets', () => {
  const first = add({}, 3400 * MB, start + H, H);
  const before = JSON.stringify(first.state);
  const repeat = add(first.state, first.usedBytes, first.at, H + Q);
  assert.equal(repeat.notify, null);
  assert.equal(repeat.state.history.length, 1);
  const revised = add(repeat.state, 3500 * MB, first.at, H + Q * 2);
  assert.equal(revised.notify, 'escalation');
  assert.equal(revised.state.history.length, 1);
  assert.equal(revised.dailyBytes, null);
  assert.equal(add(revised.state, revised.usedBytes, first.at, H + Q * 3).notify, null);
  assert.equal(JSON.stringify(first.state), before);
});

test('a new threshold or 48h estimate alerts once even at the same level', () => {
  const urgent = add(null, 4250 * MB);
  const eta = add(urgent.state, 4275 * MB, start + H);
  assert.equal(eta.level, urgent.level);
  assert.equal(eta.notify, 'escalation');
  assert.ok(eta.reasons.includes('within-48h'));
  assert.equal(eta.exhaustAt, start + 30 * H);
  const duplicate = add(eta.state, eta.usedBytes, eta.at, Q);
  assert.equal(duplicate.notify, null);
  assert.equal(duplicate.exhaustAt, eta.exhaustAt);
  assert.equal(add(duplicate.state, 4300 * MB, start + 2 * H).notify, null);
  const burst = add(add(null, 3000 * MB).state, 3490 * MB, start + H);
  assert.equal(burst.level, 'urgent');
  const crossed = add(burst.state, 3550 * MB, start + 2 * H);
  assert.equal(crossed.level, 'urgent');
  assert.equal(crossed.notify, 'escalation');
  assert.equal(add(crossed.state, 3581 * MB, start + 3 * H).notify, null);
});

test('45-minute failure, one notice regardless of fault type, then recovery', () => {
  const first = add(null, 5470 * MB, start, H);
  const poll = first.state.checkedAt;
  const lost = evaluate(first.state, null, poll + Q);
  assert.equal(lost.valid, false);
  assert.equal(lost.notify, null);
  assert.equal(lost.usedBytes, first.usedBytes);
  assert.equal(lost.at, start);
  assert.equal(lost.level, 'exhausted');
  const late = evaluate(lost.state, null, poll + 3 * Q - 1);
  assert.equal(late.notify, null);
  const fault = evaluate(late.state, null, poll + 3 * Q);
  assert.equal(fault.notify, 'check-data');
  const repeat = add(fault.state, 1, start + H, H);
  assert.equal(repeat.fault, 'counter-conflict');
  assert.equal(repeat.notify, null);
  const restored = add(repeat.state, first.usedBytes, start + H, H + Q);
  assert.equal(restored.notify, 'data-restored');
  assert.equal(restored.level, 'exhausted');
  assert.equal(restored.fault, null);
  assert.equal(add(restored.state, first.usedBytes, start + H, H + 2 * Q).notify, null);
});

test('cold-start failures carry no fabricated totals or clocks', () => {
  const miss = evaluate(undefined, null, start);
  for (const k of ['start', 'end', 'at', 'usedBytes', 'remainingBytes', 'projectedBytes',
    'exhaustAt', 'dailyBytes', 'notify']) assert.equal(miss[k], null);
  const alarm = evaluate(miss.state, null, start + 3 * Q);
  assert.equal(alarm.notify, 'check-data');
  assert.equal(add(alarm.state, 3500 * MB, start + H).notify, 'escalation');
  assert.equal(add(alarm.state, 100 * MB, start + H).notify, 'data-restored');
});

test('invalid inputs never replace the previous observation', () => {
  const at = start + 2 * H;
  const prev = add(undefined, 80, at).state;
  for (const [s, now, code] of [
    [sample(90, at), at - 1, 'out-of-order'],
    [sample(90, at - 1), at, 'out-of-order'],
    [sample(90, at), at + 3 * H + 1, 'stale-or-future'],
    [sample(90, at + 1), at, 'stale-or-future'],
    [sample(79, at), at + 1, 'counter-conflict'],
    [sample(81, at), at, 'counter-conflict'],
    [{...sample(80, at), start: start + H}, at, 'inconsistent-cycle'],
    [sample(80, end), end, 'inconsistent-cycle'],
    [{...sample(80, at), end: start + H}, at, 'inconsistent-cycle']
  ]) {
    const row = evaluate(prev, s, now);
    assert.equal(row.fault, code);
    assert.equal(row.usedBytes, 80);
    assert.equal(row.at, at);
    assert.equal(row.state.history.length, 1);
  }
  for (const amount of [NaN, -1, '90', true, 2.3, Infinity, Number.MAX_SAFE_INTEGER + 1]) {
    assert.equal(add(prev, amount, at).fault, 'invalid-counter');
  }
  assert.equal(add(prev, 80, at, 3 * H).valid, true);
  assert.throws(() => evaluate(prev, null, NaN), /QUOTA_CLOCK/);
});

test('observation gap does not manufacture a recovery or a cross-cycle trend', () => {
  let prev = add(null, 0).state;
  prev = add(prev, 300 * MB, start + D).state;
  const gap = add(prev, 300 * MB, start + 4 * D);
  assert.equal(gap.level, 'watch');
  assert.equal(gap.dailyBytes, null);
  assert.ok(gap.reasons.includes('observation-gap'));
  assert.equal(gap.notify, 'data-restored');
  assert.equal(add(gap.state, 300 * MB, gap.at, Q).notify, null);
  const nextGap = add(gap.state, 300 * MB, gap.at + 2 * D);
  assert.equal(nextGap.level, 'normal');
  assert.equal(nextGap.exhaustAt, null);
  assert.equal(nextGap.notify, 'data-restored');
  const depleted = add(null, 5500 * MB, end - H);
  const next = {start: end, end: end + 31 * D, at: end + H, bytes: 500 * MB};
  const rolled = evaluate(depleted.state, next, next.at);
  assert.equal(rolled.notify, 'new-cycle');
  assert.equal(rolled.level, 'normal');
  assert.equal(rolled.exhaustAt, null);
  assert.equal(rolled.dailyBytes, null);
  assert.equal(rolled.state.history.length, 1);
  assert.equal(evaluate(rolled.state, next, next.at + Q).notify, null);
});

test('31 days of 15-minute polls remain under 6 KiB per provider after JSON reloads', () => {
  let prev = null;
  for (let i = 0; i < 31 * 96; ++i) {
    const row = add(prev, 1000000000 + i * 35000, start + i * Q);
    const stored = JSON.stringify(row.state);
    assert.ok(Buffer.byteLength(stored) < 6 * 1024);
    assert.ok(row.state.history.length <= 145);
    if (i >= 96) assert.equal(row.dailyBytes, 96 * 35000);
    assert.equal(row.notify, null);
    prev = JSON.parse(stored);
  }
});
