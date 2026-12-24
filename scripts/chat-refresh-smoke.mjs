// node scripts/chat-refresh-smoke.mjs <playwright-core/index.mjs> [frontend/dist]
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
  '/api/csrf': { token: 'fixture', headerName: 'X-CSRF-TOKEN' },
  '/api/friends': { viewer: account.id, items: [friend] },
  '/api/friends/entry': { account, viewer: account.id, items: [friend] },
  '/api/teams': { items: [] },
  '/api/inbox/unread-count': { viewer: account.id, notices: 0, interactions: 0 },
};
const queries = [];
const errors = [];
let head = 65;
let revoked = false;
let stall = false;
const blocked = Promise.withResolvers();
try {
  const page = await browser.newPage({ serviceWorkers: 'block', viewport: { width: 1280, height: 800 } });
  await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(5000);
  await page.clock.install();
  await page.route('**/*', route => {
    const { origin, pathname: path, search, searchParams } = new URL(route.request().url());
    if (origin !== 'https://qa.invalid') return route.abort();
    if (!path.startsWith('/api/')) {
      const file = resolve(dist, /^\/(assets|icons)\//.test(path) ? path.slice(1) : 'index.html');
      assert.ok(file.startsWith(dist + sep));
      return route.fulfill({ path: file });
    }
    if (path.startsWith('/api/interactions/read-chat/')) return route.fulfill({ status: 204 });
    if (path !== room) return route.fulfill({ status: fixtures[path] ? 200 : 404, json: fixtures[path] ?? {} });
    queries.push(search);
    if (stall) return blocked.promise.then(() => route.abort());
    if (revoked) return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } });
    const before = Number(searchParams.get('cursor') || Infinity);
    const after = Number(searchParams.get('after'));
    const items = Array.from({ length: head }, (_, index) => head - index)
      .filter(n => after < n && n < before)
      .map(sequence => ({ id: String(sequence), sequence, mine: true, name: account.displayName,
        body: '글' + sequence, createdAt: '2026-12-25T01:00:00Z' }));
    return route.fulfill({ json: { viewer: account.id, items: items.slice(0, 30),
      nextCursor: items.length > 30 ? String(items[29].sequence) : null } });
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
  assert.deepEqual(queries, ['?after=100']);
  assert.deepEqual(errors, []);
  console.log('PASS Chrome · 100 messages, burst of 31, three reconciliations, push coalescing, hidden/resume, timeout recovery and 404');
} finally {
  blocked.resolve();
  await browser.close();
}
