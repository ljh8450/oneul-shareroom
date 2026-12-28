import assert from 'node:assert/strict';
import test from 'node:test';
import { suggestFocus } from '../frontend/src/features/today/focusEstimate.ts';

const item = (title, id = 'new', done = false) => ({
  title, id, completedAt: done ? '2026-12-28T06:00:00Z' : null,
});
const predict = title => suggestFocus([item(title)], {}).new;

test('cold starts use similar tasks, quantity and a neutral estimate for unknown titles', () => {
  assert.ok(predict('자료 제출') < predict('보고서 초안 작성'));
  assert.ok(predict('영어 단어 20개 암기') < predict('영어 단어 50개 암기'));
  assert.equal(predict('　수학   문제 10개 풀이'), predict('수학문제１０개풀이'));
  assert.equal(predict('CHECK EMAIL'), predict('check email'));
  assert.equal(predict('🚲'), 30);
});

test('explicit durations win, but clock readings and quarter labels do not count', () => {
  for (const [title, expected] of [
    ['읽기 17분', 17], ['복습 1시간 25분', 85], ['문제 풀이 1시간 반', 90],
    ['１.５시간 발표 준비', 90], ['논문 읽기 ２４시간', 1440], ['practice 37 min', 37],
    ['study 2 hours 10 minutes', 130], ['8시 13분 회의 / 읽기 22분', 22],
  ]) assert.equal(predict(title), expected, title);
  for (const [title, value] of [['17시 32분 온라인 강의 듣기', 32], ['1분기 보고서', 1],
    ['14:22분', 22], ['0분', 0], ['1441분', 1441]]) assert.notEqual(predict(title), value, title);
});

test('the same title adapts to the current owner’s completed examples without leaking into another call', () => {
  const tasks = [item('민법 판례 분석 1일차', 'first', true), item('민법 판례 분석 2일차')];
  assert.deepEqual(suggestFocus(tasks, { first: 65 * 60 }), { new: 65 });
  assert.deepEqual(suggestFocus(tasks, { first: 15 * 60 }), { new: 15 });
  assert.deepEqual(suggestFocus(tasks, { first: 0 }), { new: 30 });
  assert.deepEqual(suggestFocus(tasks, { first: 59 }), { new: 30 });
  assert.deepEqual(suggestFocus([tasks[1]], { first: 90 * 60 }), { new: 30 });
});

test('existing seconds are counted once, rounded up and matched by id, with a one-day ceiling', () => {
  const tasks = ['a', 'b', 'c', 'd', 'e'].map(id => item('강의 20분', id));
  const times = { a: 1201, b: 300, c: 86401, d: NaN, e: -30 };
  assert.deepEqual(suggestFocus(tasks, times), { a: 21, b: 20, c: 1440, d: 20, e: 20 });
  assert.deepEqual(suggestFocus([], times), {});
});

test('mixes similar completed samples but keeps user-specified minutes', () => {
  const tasks = [item('물류 계약서 검토 1', 'a', true), item('물류 계약서 검토 2', 'b', true),
    item('물류 계약서 검토 3', 'c'), item('물류 계약서 검토 4 (17분)', 'd')];
  const minutes = suggestFocus(tasks, { a: 70 * 60, b: 90 * 60 });
  assert.deepEqual(minutes, { c: 80, d: 17 });
  assert.deepEqual(suggestFocus(tasks.slice(0, 2), {}), {});
});

test('no network, private notes, or changes to the submitted plan', t => {
  const tasks = Object.freeze([Object.freeze({
    ...item('알고리즘 42분'),
    get memo() { assert.fail('notes must stay private'); },
    get source() { assert.fail('team references are unnecessary'); },
  })]);
  t.mock.method(globalThis, 'fetch', () => assert.fail('must run offline'));
  const seconds = Object.freeze({ new: 30 });
  assert.deepEqual(suggestFocus(tasks, seconds), { new: 42 });
  assert.deepEqual(suggestFocus(tasks, seconds), { new: 42 });
});
