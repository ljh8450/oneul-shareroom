// Run with Node 24 from the repository root: node --test scripts/field-value.test.mjs
import assert from 'node:assert/strict';
import test from 'node:test';
import { assistKind, validTemporal } from '../frontend/src/features/ai/fieldValue.ts';

test('use the declared date control when the native type falls back to text', () => {
  function field(type, attribute, title = false) {
    return { type, getAttribute: name => name === 'type' ? attribute : null,
      hasAttribute: name => name === 'data-ai-title' && title };
  }
  for (const kind of ['date', 'time', 'datetime-local']) {
    assert.equal(assistKind(field('text', kind.toUpperCase())), kind);
    assert.equal(assistKind(field(kind, kind)), kind);
  }
  assert.equal(assistKind(field('text', null, true)), 'title');
  assert.equal(assistKind(field('textarea', null)), 'text');
  assert.equal(assistKind(field('search', 'search')), 'text');
  assert.equal(assistKind(field('number', 'number')), 'number');
});

test('accept real calendar days and whole minutes in Seoul wall time', () => {
  for (const date of ['0001-01-01', '2000-02-29', '2028-02-29', '9999-12-31']) {
    assert.ok(validTemporal('date', date), date);
    assert.ok(validTemporal('datetime-local', date + 'T00:00'), date);
    assert.ok(validTemporal('datetime-local', date + 'T23:59'), date);
  }
  for (const date of ['', '0000-01-01', '1900-02-29', '2027-02-29', '2028-02-30',
    '2027-04-31', '2027-01-00', '2027-00-01', '2027-13-01', '2027-2-02', '2027-01-01T00:00']) {
    assert.equal(validTemporal('date', date), false, date);
    assert.equal(validTemporal('datetime-local', date + 'T00:00'), false, date);
  }
  for (const time of ['', '24:00', '12:60', '1:00', '00:00:01', '09:00Z', '17:30+09:00', '11:30 ']) {
    assert.equal(validTemporal('time', time), false, time);
    assert.equal(validTemporal('datetime-local', '2030-01-01T' + time), false, time);
  }
  assert.ok(validTemporal('time','23:59'));
  assert.equal(validTemporal('datetime-local','2030-01-01 12:00'), false);
});

test('honor inclusive min and max even when the browser cannot check them', () => {
  const min = '2028-02-29T10:00', max = '2028-02-29T15:00';
  for (const value of [min, max]) assert.ok(validTemporal('datetime-local', value, min, max));
  for (const value of ['2028-02-29T09:59', '2028-02-29T15:01']) {
    assert.equal(validTemporal('datetime-local', value, min, max), false);
  }
  assert.equal(validTemporal('date','2028-02-28','2028-02-29'), false);
  assert.equal(validTemporal('date','2028-03-01','','2028-02-29'), false);
});
