import assert from 'node:assert/strict';
import test from 'node:test';
import { fileEntry } from '../../../frontend/src/features/meeting/attachmentEntry.ts';

function setup() {
  const requests = [];
  const read = signal => {
    const job = { ...Promise.withResolvers(), signal };
    requests.push(job);
    return job.promise;
  };
  return { requests, first: fileEntry(read), second: fileEntry(read) };
}

const fixture = { items: [{ id: 'file' }], nextCursor: null };
const cancel = { name: 'AbortError' };
const fresh = () => new AbortController();

for (const panel of ['ai', 'attachments']) {
  test('independent cancellation by ' + panel, async () => {
    const { first, requests } = setup();
    const ctrl = fresh();
    const cancelled = first(panel, ctrl.signal);
    const kept = first(panel === 'ai' ? 'attachments' : 'ai', fresh().signal);
    assert.equal(requests.length, 1);
    ctrl.abort();
    await assert.rejects(cancelled, cancel);
    assert.equal(requests[0].signal.aborted, false);
    requests[0].resolve(fixture);
    assert.deepEqual(await kept, fixture);
  });
}

test('both readers gone cancels transport and later read starts over', async () => {
  const { first, requests } = setup();
  const a = fresh(), b = fresh();
  const uno = first('attachments', a.signal), dos = first('ai', b.signal);
  a.abort();
  b.abort();
  assert.equal(requests[0].signal.aborted, true);
  await Promise.all([assert.rejects(uno, cancel), assert.rejects(dos, cancel)]);
  await assert.rejects(first('ai', a.signal), cancel);
  const retry = first('attachments', fresh().signal);
  assert.equal(requests.length, 2);
  requests[1].resolve(fixture);
  assert.deepEqual(await retry, fixture);
});

test('different page scopes, repeated reads and later effects cannot join', async () => {
  const { first, second, requests } = setup();
  const reads = [first('ai', fresh().signal), second('attachments', fresh().signal),
    first('ai', fresh().signal)];
  await Promise.resolve();
  reads.push(first('attachments', fresh().signal));
  assert.equal(requests.length, 4);
  requests.forEach((request, index) => request.resolve(index));
  assert.deepEqual(await Promise.all(reads), [0, 1, 2, 3]);
});

test('denial rejects both consumers and is never retained', async () => {
  const { first, requests } = setup();
  const reads = [first('ai', fresh().signal), first('attachments', fresh().signal)];
  requests[0].reject(new Error('forbidden'));
  await Promise.all(reads.map(read => assert.rejects(read, /forbidden/)));
  const retry = first('ai', fresh().signal);
  assert.equal(requests.length, 2);
  requests[1].resolve(fixture);
  assert.deepEqual(await retry, fixture);
});
