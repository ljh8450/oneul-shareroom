import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';
import { clearWriteToken, writeToken, readAccount } from '../frontend/src/shared/api/session.ts';

const original = global.fetch;
afterEach(() => { clearWriteToken(); global.fetch = original; });
const signal = new AbortController().signal;
const account = id => Response.json({ id, displayName:'이름', timeZone:'Asia/Seoul', today:'2026-12-25' });
const csrf = viewer => Response.json({ viewer, headerName:'X-CSRF-TOKEN', token:'synthetic' });

test('one in-memory token per viewer, evicted on change and logout', async () => {
  let n = 0;
  global.fetch = async path => {
    if (path === '/api/me') return account('b');
    n++;
    return csrf('a');
  };
  assert.equal(await writeToken('a', signal), 'synthetic');
  assert.equal(await writeToken('a', signal), 'synthetic');
  assert.equal(n, 1);
  await readAccount(signal);
  assert.equal(await writeToken('b', signal), null);
  assert.equal(await writeToken('a', signal), 'synthetic');
  clearWriteToken();
  assert.equal(await writeToken('a', signal), 'synthetic');
  assert.equal(n, 4);
});

test('an in-flight token cannot outlive invalidation', async () => {
  global.fetch = async () => { clearWriteToken(); return csrf('a'); };
  assert.equal(await writeToken('a', signal), null);
});

test('old builds must recheck the viewer on each write', async () => {
  const paths = [];
  global.fetch = async path => {
    paths.push(path);
    return path === '/api/me' ? account('a') : csrf(undefined);
  };
  assert.equal(await writeToken('a', signal), 'synthetic');
  assert.equal(await writeToken('b', signal), null);
  assert.deepEqual(paths, ['/api/csrf','/api/me','/api/csrf','/api/me']);
});
