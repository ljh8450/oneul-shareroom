// node scripts/quiet-poll-smoke.mjs [frontend/dist] [--baseline|--previous] [--webkit]
// Intercept everything. Freeze time so requests finish at their starting tick.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core');
const baseline = process.argv.includes('--baseline');
const previous = process.argv.includes('--previous');
const seconds = baseline ? 180 : 720;
const useWebKit = process.argv.includes('--webkit');
const dist = resolve(process.argv.slice(2).find(a => !a.startsWith('--')) ?? 'frontend/dist');
const html = await readFile(resolve(dist, 'index.html'), 'utf8');
const browser = useWebKit ? await webkit.launch() : await chromium.launch({ channel: 'chrome' });
const origin = 'https://qa.invalid';
const actor = { id: 'qa', displayName: '테스트', timeZone: 'Asia/Seoul', today: '2026-12-25' };
const friend = { id: 'guest', displayName: '겨울', status: 'FRIEND', note: null };
const card = { meetingId: 'm', teamId: 't', title: '발표', stage: {title: '자료', slideCount: 3, slideIndex: 1} };
const badge = '/api/inbox/unread-count';
const targets = { friends: '/api/friends', today: '/api/today/live-stages', inbox: '/api/interactions' };
function fixed(step, from = step) {
  const reads = [];
  for (let t = from; t <= seconds; t += step) reads.push(t);
  return reads;
}
const badgePolls = baseline ? fixed(60) : previous ? [60, 180, 360, 540, 720] : [60, 180, 420, 720];
const summary = {};

async function run(tab, old, prior, current) {
  const page = await browser.newPage({ serviceWorkers: 'block' });
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(4000);
  const time = Date.parse('2026-12-25T00:00:00Z');
  await page.clock.install({ time });
  await page.clock.pauseAt(time + 10_000);
  await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
  let second = 0;
  const target = targets[tab];
  const reads = new Map([[target, []], [badge, []], ['/api/notices', []]]);
  const pending = new Set();
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/api/')) pending.add(request);
  });
  page.on('requestfinished', request => pending.delete(request));
  page.on('requestfailed', request => pending.delete(request));
  const data = {
    '/api/me': actor,
    '/api/friends/entry': { account: actor, viewer: actor.id, items: [friend] },
    '/api/friends': { viewer: actor.id, items: [friend] },
    '/api/today': { date: actor.today, meetings: [], tasks: [], unplannedTasks: [], events: [], progress: { total: 0, done: 0 } },
    '/api/today/live-stages': { items: [] },
    '/api/interactions': { viewer: actor.id, items: [] },
    '/api/notices': { items: [], nextCursor: null, unreadCount: 0 },
    [badge]: { viewer: actor.id, interactions: 0, notices: 0 },
  };
  let failure;
  let held;
  await page.route('**/*', async route => {
    const { origin: host, pathname } = new URL(route.request().url());
    if (host !== origin) return route.abort();
    if (pathname === '/' + tab) return route.fulfill({ contentType: 'text/html', body: html });
    if (/^\/assets\/[\w.-]+\.(js|css)$/.test(pathname))
      return route.fulfill({ path: resolve(dist, pathname.slice(1)) });
    reads.get(pathname)?.push(second);
    if (held && pathname === badge) await held.promise;
    if (failure && pathname === target) return route.fulfill(failure);
    return route.fulfill({ status: data[pathname] ? 200 : 404, json: data[pathname] ?? {} });
  });
  const count = (path = target) => reads.get(path).length;
  async function settle(expected = count(), badges = count(badge)) {
    // Keep the clock frozen until the intercepted read and its React effects
    // settle, even on a busy machine or a WebKit process swap.
    const deadline = Date.now() + 4000;
    do {
      await page.waitForTimeout(40);
      assert.ok(Date.now() < deadline, JSON.stringify({ tab, second, expected, badges, reads: Object.fromEntries(reads), errors }));
    } while (pending.size || count() < expected || count(badge) < badges);
    await page.waitForTimeout(60);
  }
  async function advance(seconds, read = false, badgeRead = false) {
    const expected = count() + Number(read), badges = count(badge) + Number(badgeRead);
    second += seconds;
    await page.clock.fastForward(seconds * 1000);
    await settle(expected, badges);
  }
  async function visibility(hidden) {
    const expected = count() + Number(!hidden), badges = count(badge) + Number(!hidden);
    await page.evaluate(hidden => {
      Object.defineProperty(document, 'hidden', { configurable: true, value: hidden });
      Object.defineProperty(document, 'visibilityState', { configurable: true, value: hidden ? 'hidden' : 'visible' });
      document.dispatchEvent(new Event('visibilitychange'));
    }, hidden);
    await settle(expected, badges);
  }
  await page.goto(origin + '/' + tab);
  await page.waitForLoadState('networkidle');
  // React may defer revealing today's lazy chunk after its initial import.
  await page.clock.fastForward(500);
  await settle(tab === 'friends' ? 0 : 1, 1);
  assert.deepEqual(errors, []);
  assert.equal(count(), tab === 'friends' ? 0 : 1, tab); // combined /friends/entry at t=0
  assert.equal(count(badge), 1);
  // Stop at all boundaries in the two versions being compared.
  const expected = baseline ? old : previous ? prior : current;
  const boundaries = baseline ? [...old, ...fixed(60)] : [...prior, ...current, 60, 180, 360, 420, 540, 720];
  for (const s of [...new Set(boundaries)].sort((a, b) => a - b)) {
    await advance(s - second, expected.includes(s), badgePolls.includes(s));
  }
  const polls = path => reads.get(path).filter(t => t > 0);
  assert.deepEqual(polls(target), expected, tab);
  assert.deepEqual(polls(badge), badgePolls, 'badge');
  summary[tab] = { polls: polls(target), badge: polls(badge) };
  if (!baseline && !previous) {
    const before = count();
    const badges = count(badge);
    await visibility(true);
    await page.evaluate(() => window.dispatchEvent(new Event('shareroom:inbox-changed')));
    await advance(300);
    assert.equal(count(), before, 'no hidden poll');
    assert.equal(count(badge), badges);
    data[badge].notices = 2;
    if (tab === 'today') data[target].items = [card];
    if (tab === 'friends') data[target].items = [{ ...friend, status: 'RECEIVED' }];
    await visibility(false);
    assert.equal(count(), before + 1, 'exactly one refresh via session');
    assert.equal(count(badge), badges + 1);
    assert.equal(await page.locator('#inbox-unread').innerText(), '2');
    if (tab === 'today' || tab === 'friends') {
      const step = tab === 'today' ? 10 : 12;
      await page.locator(tab === 'today' ? '.today-live-stages' : '.friend-requests').waitFor();
      await advance(step, true);
      await advance(step, true);
      assert.equal(count(), before + 3, 'live card or pending invitation keeps its fast cadence');
      failure = { status: 429, headers: { 'Retry-After': '40' }, json: { code: 'RATE_LIMITED' } };
      await advance(step, true);
      failure = undefined;
      await advance(39);
      assert.equal(count(), before + 4);
      await advance(1, true);
      assert.equal(count(), before + 5);
      failure = { status: 503, json: {} };
      await advance(step, true);
      failure = undefined;
      await page.evaluate(() => window.dispatchEvent(new Event('online')));
      await settle(before + 7);
      assert.equal(count(), before + 7, 'online retries failed read immediately');
      if (tab === 'today') {
        await page.setViewportSize({ width: 390, height: 844 });
        await page.locator('.mobile-views [data-view="할 일"]').evaluate(button => button.click());
        await page.locator('.today-live-stages').waitFor({ state: 'detached' });
        await advance(60);
        assert.equal(count(), before + 7, 'no stage checks behind a different mobile panel');
        await page.locator('.mobile-views [data-view="일정"]').evaluate(button => button.click());
        await page.locator('.today-live-stages').waitFor();
        assert.equal(count(), before + 8, 'returning to schedule immediately reloads stages');
      } else {
        await page.evaluate(() => {
          for (let n = 0; n < 5; n++)
            navigator.serviceWorker.dispatchEvent(new MessageEvent('message', { data: 'friends-changed' }));
        });
        await advance(0.5, true);
        assert.equal(count(), before + 8, 'friend requests wake the list once per burst');
      }
    } else {
      const notices = count('/api/notices');
      data[badge].notices = 0;
      const burst = () => page.evaluate(() => {
        for (let n = 0; n < 10; n++) {
          window.dispatchEvent(new Event('shareroom:inbox-changed'));
          navigator.serviceWorker.dispatchEvent(new MessageEvent('message', { data: 'inbox-changed' }));
        }
      });
      await burst();
      await advance(0.499);
      assert.equal(count(badge), badges + 1);
      await advance(0.001, true, true);
      assert.equal(count(), before + 2);
      assert.equal(count('/api/notices'), notices + 1);
      assert.equal(count(badge), badges + 2);
      assert.equal(await page.locator('#inbox-unread').count(), 0);
      held = Promise.withResolvers();
      const started = page.waitForRequest(request => request.url() === origin + badge);
      await burst();
      await page.clock.fastForward(500);
      await started;
      await burst();
      await page.clock.fastForward(500);
      await page.waitForTimeout(100);
      assert.equal(count(badge), badges + 3, 'no cancellation loop during a slow count');
      held.resolve();
      held = undefined;
      await settle(before + 4, badges + 4);
      assert.equal(count(badge), badges + 4, 'one trailing read after the slow count');
      await page.getByRole('button', { name: '알림함 새로고침' }).evaluate(button => button.click());
      await settle(before + 5, badges + 5);
      assert.equal(count(badge), badges + 5, 'manual refresh stays immediate');
    }
  }
  assert.deepEqual(errors, []);
  await page.close();
}

try {
  await run('friends', fixed(12), [12, 36, ...fixed(60, 84)], [12, 36, 84, 180, 372, 672]);
  await run('today', fixed(10), [10, 30, ...fixed(60, 70)], [10, 30, 70, 150, ...fixed(120, 270)]);
  await run('inbox', fixed(20), [20, ...fixed(60)], [20, 60, 140, ...fixed(120, 260)]);
  console.log(JSON.stringify({ baseline, previous, engine: useWebKit ? 'webkit' : 'chrome', version: browser.version(),
    bundle: html.match(/\/assets\/(index-[^"]+\.js)/)?.[1], seconds, summary }));
} finally {
  await browser.close();
}
