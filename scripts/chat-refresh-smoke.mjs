// node scripts/chat-refresh-smoke.mjs <playwright-core/index.mjs> [frontend/dist] [--before-badge]
// Chrome, synthetic room, virtual clock. All HTTP requests are intercepted.
import assert from 'node:assert/strict';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';
import { setTimeout as wait } from 'node:timers/promises';

const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const dist = resolve(process.argv[3] ?? 'frontend/dist');
const browser = await chromium.launch({ channel: 'chrome' });
const account = { id: 'qa', displayName: '하늘', today: '2026-12-25', timeZone: 'Asia/Seoul' };
const friend = { id: '11111111-1111-4111-8111-111111111111', status: 'FRIEND', displayName: '겨울', note: null };
const room = '/api/friends/' + friend.id + '/chat';
const fixtures = {
  '/api/me': account,
  '/api/csrf': { token: 'fixture', headerName: 'X-CSRF-TOKEN', viewer: account.id },
  '/api/friends': { viewer: account.id, items: [friend] },
  '/api/friends/entry': { account, viewer: account.id, items: [friend] },
  '/api/teams': { items: [] },
  '/api/inbox/unread-count': { viewer: account.id, notices: 0, interactions: 0 },
};
const queries = [];
const errors = [];
const receipts = [];
const incoming = new Set();
const sockets = [];
let csrfReads = 0;
let countReads = 0;
let readMode = 'valid';
let heldReceipt;
let live = false;
let echo = true;
function item(sequence) {
  return { id: String(sequence), sequence, mine: !incoming.has(sequence), name: account.displayName,
    body: '글' + sequence, createdAt: '2026-12-25T01:00:00Z' };
}
function frame(sequence) {
  return JSON.stringify({ type: 'message', message: item(sequence), previous: sequence - 1 });
}
let head = 65;
let revoked = false;
let stall = false;
const blocked = Promise.withResolvers();
const stale = Promise.withResolvers();
let hold = false;
try {
  const page = await browser.newPage({ serviceWorkers: 'block', viewport: { width: 1280, height: 800 } });
  await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(5000);
  await page.clock.install();
  await page.addInitScript(() => {
    if (!location.search.includes('live')) window.WebSocket = undefined;
  });
  await page.route('**/*', route => {
    const { origin, pathname: path, search, searchParams } = new URL(route.request().url());
    if (origin !== 'https://qa.invalid') return route.abort();
    if (!path.startsWith('/api/')) {
      const file = resolve(dist, /^\/(assets|icons)\//.test(path) ? path.slice(1) : 'index.html');
      assert.ok(file.startsWith(dist + sep));
      return route.fulfill({ path: file });
    }
    if (live && path === '/api/csrf') csrfReads++;
    if (live && path === '/api/inbox/unread-count') countReads++;
    if (path.startsWith('/api/interactions/read-chat/')) {
      assert.equal(route.request().headers()['x-csrf-token'], 'fixture');
      assert.equal(route.request().headers()['x-expected-account'], account.id);
      assert.equal(route.request().headers()['x-inbox-count'], '1');
      if (live) receipts.push(path.split('/').at(-1));
      const answer = () => route.fulfill({ status: 204, headers: {
        'X-Inbox-Viewer': readMode === 'wrong' ? 'other' : account.id,
        'X-Inbox-Count': readMode === 'invalid' ? '-2' : '2',
      } });
      if (readMode === 'fail') return route.fulfill({ status: 503, json: {} });
      if (heldReceipt) return heldReceipt.promise.then(answer);
      return answer();
    }
    if (path !== room) return route.fulfill({ status: fixtures[path] ? 200 : 404, json: fixtures[path] ?? {} });
    if (route.request().method() === 'POST') {
      assert.equal(route.request().postDataJSON().body, '글' + ++head);
      if (echo) sockets.at(-1).send(frame(head));
      return route.fulfill({ status: 204, headers: { 'X-Chat-Message': String(head) } });
    }
    queries.push(search);
    if (stall) return blocked.promise.then(() => route.abort());
    if (revoked) return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } });
    const before = Number(searchParams.get('cursor') || Infinity);
    const after = Number(searchParams.get('after'));
    const items = Array.from({ length: head }, (_, index) => head - index)
      .filter(n => after < n && n < before)
      .map(item);
    const send = () => route.fulfill({ json: { viewer: account.id, items: items.slice(0, 30),
      nextCursor: items.length > 30 ? String(items[29].sequence) : null } });
    return hold ? stale.promise.then(send) : send();
  });

  async function check(expected, first) {
    const bubbles = page.locator('.chat-line .chat-bubble');
    for (let i = 0; i < 100 && (queries.length < expected.length || await bubbles.count() !== head - first + 1); i++)
      await wait(40);
    await wait(100);
    assert.deepEqual(queries.splice(0), expected);
    assert.deepEqual(await bubbles.allTextContents(), Array.from({ length: head - first + 1 }, (_, i) => '글' + (first + i)));
  }

  await page.goto('https://qa.invalid/friends#chat-' + friend.id);
  await check([''], 36);
  const earlier = page.locator('.chat-feed button.chat-link');
  await earlier.click();
  await check(['?after=65', '?cursor=36'], 6);
  head = 68;
  await page.clock.fastForward(5000);
  await check(['?after=65'], 6);
  head = 99;
  await page.clock.fastForward(2500);
  const cursors = ['?cursor=70', '?cursor=40', '?cursor=10'];
  await check(['?after=68', ...cursors], 6);
  for (let i = 0; i < 3; i++) {
    await page.clock.fastForward(61_000);
    await check(['', ...cursors], 6);
    await page.clock.fastForward(12_100);
    await check([], 6);
    await page.clock.fastForward(12_100);
    await check(['?after=99'], 6);
  }
  await page.evaluate(() => window.dispatchEvent(new Event('shareroom:inbox-changed')));
  await page.clock.fastForward(500);
  await check([], 6);
  head = 100;
  await page.evaluate(() => {
    for (let n = 0; n < 3; n++)
      navigator.serviceWorker.dispatchEvent(new MessageEvent('message', { data: 'inbox-changed' }));
  });
  await page.clock.fastForward(200);
  await check(['?after=99'], 6);
  await earlier.click();
  await check(['?after=100', '?cursor=6'], 1);
  const visibility = hidden => page.evaluate(value => {
    Object.defineProperty(document, 'hidden', { configurable: true, value });
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: value ? 'hidden' : 'visible' });
    document.dispatchEvent(new Event('visibilitychange'));
  }, hidden);
  await visibility(true);
  await page.clock.fastForward(65_000);
  await check([], 1);
  await visibility(false);
  await check(['', '?cursor=71', '?cursor=41', '?cursor=11'], 1);
  stall = true;
  await page.clock.fastForward(2500);
  await check(['?after=100'], 1);
  await page.clock.fastForward(20_001);
  await page.getByRole('button', { name: '다시 불러오기', exact: true }).waitFor();
  stall = false;
  blocked.resolve();
  await wait(100);
  await page.clock.fastForward(6100);
  await check(['', '?cursor=71', '?cursor=41', '?cursor=11'], 1);
  revoked = true;
  await page.clock.fastForward(2500);
  await page.locator('.chat-system[role=alert]').waitFor();
  assert.equal(await page.locator('.chat-line').count(), 0);
  await page.clock.fastForward(65_000);
  assert.deepEqual(queries.splice(0), ['?after=100']);
  assert.deepEqual(errors, []);
  console.log('PASS Chrome · 100 messages, burst of 31, three reconciliations, push coalescing, hidden/resume, timeout recovery and 404');

  live = true;
  head = 3;
  revoked = false;
  await page.routeWebSocket('**/chat/live', socket => {
    assert.equal(socket.url(), 'wss://qa.invalid' + room + '/live');
    sockets.push(socket);
    socket.send(JSON.stringify({ type: 'ready', viewer: account.id }));
  });
  await page.goto('https://qa.invalid/friends?live#chat-' + friend.id);
  await check(['', '?after=3'], 1);
  hold = true;
  sockets[0].send(JSON.stringify({ type: 'refresh' }));
  for (let i = 0; i < 100 && !queries.length; i++) await wait(40);
  assert.deepEqual(queries, ['?after=3']);
  for (let n = 4; n <= 6; n++) {
    incoming.add(++head);
    sockets[0].send(frame(head));
    sockets[0].send(frame(head)); // duplicate must not appear or issue another read
    if (hold) {
      await wait(120);
      hold = false;
      stale.resolve();
    }
    await check(n === 4 ? ['?after=3'] : [], 1);
    await page.clock.fastForward(n === 6 ? 2400 : 5000);
  }
  await check([], 1);
  assert.deepEqual(receipts, ['6']);
  await page.clock.fastForward(600);
  await page.locator('#inbox-unread').waitFor({ state: 'attached' });
  assert.equal(countReads, 1);
  incoming.add(++head);
  sockets[0].send(frame(head));
  await check([], 1);
  await page.evaluate(() => navigator.serviceWorker.dispatchEvent(new MessageEvent('message', { data: 'inbox-changed' })));
  await page.clock.fastForward(6200);
  await check([], 1);
  assert.deepEqual(receipts, ['6', '7']);

  for (echo of [true, false]) {
    await page.getByLabel('채팅 메시지').fill('글' + (head + 1));
    await page.getByRole('button', { name: '채팅 보내기' }).click();
    await page.locator('.chat-sending').waitFor({ state: 'hidden' });
    await page.clock.fastForward(1700);
    await check(echo ? [] : ['?after=8'], 1);
  }
  head += 2; // missed sequence 10, repair without jumping over it
  sockets[0].send(frame(head));
  await check(['?after=9'], 1);
  await sockets[0].close({ code: 1001 });
  await check(['?after=11'], 1);
  head++;
  await page.clock.fastForward(3100);
  await check(['?after=11'], 1);
  assert.equal(sockets.length, 2);
  incoming.add(++head);
  sockets[1].send(frame(head));
  await check([], 1);
  await page.locator('.chat-message').last().scrollIntoViewIfNeeded();
  await wait(250);
  await visibility(true);
  await wait(200);
  await page.clock.fastForward(125_000);
  await check([], 1);
  assert.deepEqual(receipts, ['6', '7', '13']);
  assert.equal(csrfReads, 1);
  assert.equal(sockets.length, 2);
  assert.deepEqual(errors, []);
  console.log('PASS Chrome · live frames, visible receipts, echo timeout, gap repair, reconnect and hidden suspension');

  // New page, the same four inbound messages five seconds apart as one
  // benchmark burst. Freeze time to separate frame, push, POST and response.
  const before = process.argv.includes('--before-badge');
  head = 1;
  incoming.clear();
  await page.goto('https://qa.invalid/friends?live=badge#chat-' + friend.id);
  await check(['', '?after=1'], 1);
  await page.clock.pauseAt(new Date(await page.evaluate(() => Date.now()) + 1500));
  const push = () => page.evaluate(() =>
    navigator.serviceWorker.dispatchEvent(new MessageEvent('message', { data: 'inbox-changed' })));
  const advance = async ms => {
    await page.clock.runFor(ms);
    await wait(120);
  };
  const arrive = async () => {
    incoming.add(++head);
    sockets.at(-1).send(frame(head));
    await page.locator('.chat-message').last().waitFor();
    await check([], 1);
    await page.locator('.chat-message').last().evaluate(el => el.scrollIntoView());
    await advance(40);
    await push();
  };
  const startReads = countReads;
  receipts.length = 0;
  for (let i = 0; i < 4; i++) {
    await arrive();
    // Routed HTTP responses run outside the virtual clock. Settle the old
    // 500ms GET before the POST, and the POST before its t=14s deadline.
    await advance(650);
    if (i === 2) await advance(1550);
    await advance(i === 2 ? 2760 : 4310);
  }
  await advance(2000);
  assert.deepEqual(receipts, ['4', '5']);
  assert.equal(countReads - startReads, before ? 4 : 0);
  assert.equal(await page.locator('#inbox-unread').textContent(), '2');
  console.log('BADGE', JSON.stringify({ before, frames: 4, pushes: 4, posts: receipts.length,
    extraGets: countReads - startReads }));
  if (!before) {
    const expectOne = async activity => {
      const start = countReads;
      await activity();
      assert.equal(countReads - start, 1);
    };
    await expectOne(async () => {
      await push(); // no observed read
      await advance(499);
      assert.equal(countReads, startReads);
      await advance(1);
    });
    await expectOne(async () => {
      await arrive();
      await advance(700);
      await page.evaluate(() => window.dispatchEvent(new CustomEvent('shareroom:inbox-changed',
        { detail: { manual: true } })));
      await wait(150);
    });
    await advance(6100);
    for (readMode of ['wrong', 'invalid', 'fail']) {
      await expectOne(async () => {
        await arrive();
        await advance(6200);
        await advance(550);
        assert.equal(await page.locator('#inbox-unread').count(), 0);
      });
    }
    readMode = 'valid';
    await expectOne(async () => {
      heldReceipt = Promise.withResolvers();
      await arrive();
      await advance(6200);
      assert.equal(receipts.at(-1), String(head));
      await push(); // too late for the current POST to cover
      heldReceipt.resolve();
      heldReceipt = undefined;
      await wait(120);
      await advance(550);
    });
    heldReceipt = Promise.withResolvers();
    await expectOne(async () => {
      await arrive();
      for (let i = 0; i < 7; i++) {
        await advance(1900);
        await push();
      }
      await advance(701); // a continuous stream must not starve the badge
    });
    await expectOne(async () => {
      heldReceipt.resolve(); // POST started before the completed GET, recheck
      heldReceipt = undefined;
      await wait(120);
      await advance(550);
      assert.equal(await page.locator('#inbox-unread').count(), 0);
    });
    assert.deepEqual(errors, []);
    console.log('PASS Chrome · manual, unobserved, wrong viewer, invalid count, 503, late push, capped wait and stale POST');
  }
} finally {
  heldReceipt?.resolve();
  blocked.resolve();
  stale.resolve();
  await browser.close();
}
