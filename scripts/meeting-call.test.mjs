import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { registerHooks, stripTypeScriptTypes } from 'node:module';
import test from 'node:test';

// Resolve the frontend's extensionless imports and transform TS parameter properties under Node 24.
const sourceRoot = new URL('../frontend/src/', import.meta.url).href;
const hooks = registerHooks({
  resolve(name, context, next) {
    if (context.parentURL?.startsWith(sourceRoot) && name.startsWith('.') && !name.endsWith('.ts')) name += '.ts';
    return next(name, context);
  },
  load(url, context, next) {
    if (!url.startsWith(sourceRoot) || !url.endsWith('.ts')) return next(url, context);
    const source = stripTypeScriptTypes(readFileSync(new URL(url), 'utf8'), { mode: 'transform' });
    return { source, format: 'module', shortCircuit: true };
  },
});
globalThis.window = Object.assign(new EventTarget(), { setTimeout, clearTimeout });
globalThis.document = new EventTarget();
const { MeetingCall } = await import('../frontend/src/features/meeting/live/meetingCall.ts');
hooks.deregister();

function callWith(t, response) {
  const requests = [], ended = [];
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    if (url === '/api/csrf') return Response.json({ headerName: 'X-CSRF-TOKEN', token: 'fixture' });
    if (url === '/api/me') return Response.json({
      id: 'member', displayName: '테스트', timeZone: 'Asia/Seoul', today: '2026-12-22',
    });
    requests.push(options.method + ' ' + url);
    if (options.method === 'DELETE') return new Response(null, { status: 204 });
    return response.clone();
  });
  const call = new MeetingCall('/room', 'member', () => {}, (message, lost) => ended.push({ message, lost }));
  return { call, requests, ended };
}

test('429 preserves the server delay and does not repeat admission or signal lost access', async t => {
  const { call, requests, ended } = callWith(t, Response.json({ code: 'RATE_LIMITED' }, {
    status: 429, headers: { 'Retry-After': '20' },
  }));
  await call.join();
  assert.deepEqual(requests, ['POST /room/media-session']);
  assert.deepEqual(ended, [{ message: '통화 요청이 많아요. 20초 후 다시 입장해 주세요.', lost: false }]);
});

test('429 without a usable delay gives a temporary wait prompt even for a non-JSON response', async t => {
  const { call, requests, ended } = callWith(t, new Response('busy', {
    status: 429, headers: { 'Retry-After': '-1' },
  }));
  await call.join();
  assert.equal(requests.length, 1);
  assert.deepEqual(ended, [{ message: '통화 요청이 많아요. 잠시 후 다시 입장해 주세요.', lost: false }]);
});

test('revoked access still ends the call as an authorization failure', async t => {
  const { call, requests, ended } = callWith(t, Response.json({ code: 'FORBIDDEN' }, { status: 403 }));
  await call.join();
  assert.equal(requests.length, 1);
  assert.equal(ended[0].lost, true);
  assert.match(ended[0].message, /권한/);
});

test('a freeze after a successful admission leaves once, even if pagehide follows', async t => {
  const { call, requests, ended } = callWith(t, Response.json({
    selfId: 'self', peers: [{ id: 'self' }], signals: [], ice: {},
  }));
  await call.join();
  document.dispatchEvent(new Event('freeze'));
  window.dispatchEvent(new Event('pagehide'));
  assert.deepEqual(requests, ['POST /room/media-session', 'DELETE /room/media-session/self']);
  assert.equal(ended.length, 1);
  assert.equal(ended[0].lost, false);
  assert.match(ended[0].message, /연결이 끊겨/);
});

test('an idle room slows down, foregrounding wakes a single sync and leaving cancels it', async t => {
  const { call, requests } = callWith(t, Response.json({
    selfId: 'self', peers: [{ id: 'self' }], signals: [], ice: {},
  }));
  let now = 0;
  const timers = new Set();
  const delays = [];
  t.mock.method(Date, 'now', () => now);
  t.mock.method(window, 'setTimeout', (callback, delay) => {
    const timer = { callback, delay };
    delays.push(delay);
    timers.add(timer);
    return timer;
  });
  t.mock.method(window, 'clearTimeout', timer => timers.delete(timer));
  async function next(expected) {
    assert.equal(timers.size, 1);
    const [timer] = timers;
    assert.equal(timer.delay, expected);
    timers.delete(timer);
    now += expected;
    await timer.callback();
  }
  try {
    await call.join();
    for (const delay of [900, 900, 900, 5000, 5000]) await next(delay);
    assert.ok(delays.includes(6500));
    assert.ok(5000 + 2 * 6500 + 250 < 20000);
    document.dispatchEvent(new Event('visibilitychange'));
    document.dispatchEvent(new Event('visibilitychange'));
    await next(0);
    await next(900);
    assert.equal(requests.filter(url => url.includes('/sync?')).length, 7);
  } finally {
    call.close();
  }
  assert.equal(timers.size, 0);
});
