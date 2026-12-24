// node scripts/friend-tab-safety.mjs [frontend/dist] [--webkit] > result.json
// Only the tab links navigate after opening /teams. Each case gets a fresh, offline profile.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { resolve, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core');
const dist = resolve(process.argv.slice(2).find(arg => !arg.startsWith('--'))
  ?? fileURLToPath(new URL('../frontend/dist', import.meta.url)));
const html = await readFile(resolve(dist, 'index.html'), 'utf8');
const useWebKit = process.argv.includes('--webkit');
const browser = useWebKit ? await webkit.launch() : await chromium.launch({channel: 'chrome'});
const origin = 'http://localhost:43917';
const viewport = {width: 390, height: 844};
const me = '/api/me';
const list = '/api/friends';
const account = {id: 'user-a', displayName: '가을', today: '2026-12-24', timeZone: 'Asia/Seoul'};
const friend = {id: '8eb61f2f-b4bf-45cd-b9ea-056396cf96da', status: 'FRIEND', displayName: '겨울친구', note: '비공개메모'};
const received = {id: '051af50c-9633-49a1-ba94-593b62cc67dc', status: 'RECEIVED', displayName: '받은요청', note: null};
const sent = {id: '279c8392-bf29-4f76-843f-3140ad2917cb', status: 'SENT', displayName: '보낸요청', note: null};
const replacement = {id: '20d4fa50-0b95-4ee3-a91c-ddab23d92b01', status: 'FRIEND', displayName: '새로운친구', note: null};
const privateFields = [friend.note, received.displayName, sent.displayName];
const allFields = [friend.displayName, ...privateFields];
const chat = list + '/' + friend.id + '/chat';
const results = [];

async function run(name, scenario, clock = false) {
  const page = await browser.newPage({viewport, hasTouch: true, isMobile: true, serviceWorkers: 'block'});
  const state = {actor: account, items: [friend, received, sent]};
  const errors = [];
  const reads = [];
  const gates = new Map();
  const pending = new Set();
  const count = path => reads.filter(p => p === path).length;
  const chats = () => reads.filter(p => p.endsWith('/chat'));
  const nav = tab => page.locator('.workspace-nav a[href="/' + tab + '"]');
  // Windows WebKit can inherit host Shift/Ctrl on a touch, opening a new window.
  // Exercise ordinary same-window navigation here and use touch input in Chromium.
  const activate = tab => useWebKit ? nav(tab).click({modifiers: []}) : nav(tab).tap();
  const contact = page.locator('.friend-contact');
  const frames = () => page.evaluate(() => new Promise(done =>
    requestAnimationFrame(() => requestAnimationFrame(() => done()))));
  const response = path => page.waitForResponse(r => new URL(r.url()).pathname === path);
  page.setDefaultTimeout(6500);
  page.on('pageerror', error => errors.push(error.message));

  // Each gate blocks only the next request. Extra reads are counted, never merged.
  function hold(path) {
    assert.ok(!gates.has(path));
    const gate = Promise.withResolvers();
    gates.set(path, gate);
    pending.add(gate);
    return async (override, cancelled = false) => {
      assert.ok(!gates.has(path), 'No pending request for ' + path);
      const received = cancelled ? null : response(path);
      gate.resolve(override);
      pending.delete(gate);
      await received;
      await frames();
    };
  }

  async function routeMock(route) {
    const request = route.request();
    const {origin: host, pathname} = new URL(request.url());
    if (host !== origin) return route.abort();
    if (!pathname.startsWith('/api/')) {
      const file = resolve(dist, /^\/(assets|icons)\//.test(pathname) ? pathname.slice(1) : 'index.html');
      assert.ok(file.startsWith(dist + sep));
      return route.fulfill({path: file});
    }
    if (request.method() !== 'GET') errors.push(request.method() + ' ' + pathname);
    reads.push(pathname);
    // Capture the original viewer and rows even when a delayed reply crosses an account change.
    const {actor, items} = state;
    const json = {
      [me]: actor,
      [list]: {viewer: actor.id, items},
      [chat]: {viewer: actor.id, items: [], nextCursor: null},
      '/api/teams': {items: [{id: '124c2232-5509-494b-9209-37793a7131ba', name: '스터디', role: 'LEADER'}]},
      '/api/inbox/unread-count': {viewer: actor.id, notices: 0, interactions: 0},
    }[pathname];
    const gate = gates.get(pathname);
    gates.delete(pathname);
    const override = gate && await gate.promise;
    return route.fulfill(override ?? {status: json ? 200 : 404, json: json ?? {}});
  }

  // Include hidden DOM, attributes and rows that appear only between two assertions.
  async function guard(fields = allFields) {
    await page.evaluate(fields => {
      let leaked = false;
      const inspect = records => {
        const matches = text => fields.some(field => text.includes(field));
        leaked ||= matches(document.body.innerHTML) || records.some(record =>
          [...record.addedNodes].some(node => matches(node.outerHTML ?? node.textContent ?? '')));
      };
      const observer = new MutationObserver(inspect);
      inspect([]);
      observer.observe(document.body, {childList: true, subtree: true, characterData: true, attributes: true});
      window.finishGuard = () => {
        inspect(observer.takeRecords());
        observer.disconnect();
        return leaked;
      };
    }, fields);
    return async () => assert.equal(await page.evaluate(() => window.finishGuard()), false, 'Unexpected friend data in DOM');
  }

  async function empty() {
    assert.equal(await page.locator('.friend-contact, .friend-requests').count(), 0);
    assert.ok(await page.evaluate(fields => fields.every(field => !document.body.innerHTML.includes(field)), allFields));
  }

  async function enter() {
    const before = count(list);
    const pendingSession = gates.has(me);
    const waits = [me, list].map(path => gates.has(path)
      ? page.waitForRequest(r => new URL(r.url()).pathname === path)
      : response(path));
    await Promise.all([...waits, activate('friends')]);
    if (pendingSession) await page.locator('.friends-loading').waitFor();
    await frames();
    assert.equal(count(list), before + 1, 'Expected exactly one list read per tap');
    if (pendingSession) await empty();
  }

  async function teams() {
    await activate('teams');
    await page.locator('.team-row').waitFor();
  }

  async function full() {
    await contact.filter({hasText: friend.displayName}).filter({hasText: friend.note}).waitFor();
    await page.locator('.friend-requests').filter({hasText: received.displayName}).filter({hasText: sent.displayName}).waitFor();
  }

  async function fresh() {
    await contact.filter({hasText: replacement.displayName}).waitFor();
    await frames();
    assert.equal(await contact.count(), 1);
    assert.ok(await page.evaluate(fields => fields.every(field => !document.body.innerHTML.includes(field)), allFields));
  }

  async function seed() {
    await enter();
    await full();
    await teams();
  }

  async function previewTap() {
    await contact.filter({hasText: friend.displayName}).waitFor();
    assert.equal(await page.locator('.friend-requests').count(), 0);
    await contact.tap();
    await frames();
    assert.deepEqual(chats(), []);
    assert.equal(await page.locator('dialog.chat-dock').count(), 0);
  }

  try {
    if (clock) await page.clock.install();
    await page.route('**/*', routeMock);
    await page.goto(origin + '/teams');
    await page.locator('.team-row').waitFor();
    await page.locator('.consent-close').click();
    await page.locator('.app-consent').waitFor({state: 'hidden'});
    assert.equal(count(list), 0);
    const {lists, expectedChats = []} = await scenario({
      page, state, hold, guard, empty, enter, teams, full, fresh, seed, previewTap, frames, count,
    });
    await frames();
    assert.equal(count(list), lists);
    assert.deepEqual(chats(), expectedChats);
    assert.deepEqual(errors, []);
    results.push({name, passed: true, sessions: count(me), lists, chats: chats().length});
  } catch (error) {
    throw new Error(name + ' failed', {cause: error});
  } finally {
    for (const gate of pending) gate.resolve();
    await page.close();
  }
}

const failure = status => ({status, json: {code: status === 403 ? 'FORBIDDEN' : 'SERVER_ERROR'}});

try {
  await run('first-and-repeat-session-gates', async ({page, hold, guard, enter, full, teams, previewTap}) => {
    const first = await guard();
    const firstSession = hold(me);
    await enter(); // The full list arrives before session verification.
    const headerBottom = () => page.locator('.friend-list header').evaluate(node => node.getBoundingClientRect().bottom);
    const pendingBottom = await headerBottom();
    assert.equal(await page.locator('.team-account h2').isVisible(), false);
    await first();
    await firstSession();
    await full();
    assert.ok(Math.abs(pendingBottom - await headerBottom()) <= 1, 'Mobile friend list shifted after verification');
    await teams();

    const repeat = await guard();
    const session = hold(me);
    const latest = hold(list);
    await enter();
    await repeat();
    const privateData = await guard(privateFields);
    await session();
    await previewTap();
    assert.ok(Math.abs(pendingBottom - await headerBottom()) <= 1, 'Preview moved the list header');
    await privateData();
    await latest();
    await page.getByRole('dialog', {name: '친구 채팅'}).waitFor();
    return {lists: 2, expectedChats: [chat]};
  });

  await run('removed-before-chat', async ({state, seed, hold, guard, enter, previewTap, fresh}) => {
    await seed();
    state.items = [replacement];
    const privateData = await guard(privateFields);
    const latest = hold(list);
    await enter();
    await previewTap();
    await latest();
    await fresh();
    await privateData();
    return {lists: 2};
  });

  for (const removed of [false, true]) {
    await run(removed ? 'removed-before-cheer' : 'verified-cheer', async ({page, state, seed, hold, enter, fresh}) => {
      await seed();
      if (removed) state.items = [replacement];
      const latest = hold(list);
      await enter();
      await page.locator('.friend-cheer').tap();
      const dialog = page.locator('.friend-cheer-dialog');
      assert.equal(await dialog.count(), 0);
      await latest();
      if (removed) {
        await fresh();
        assert.equal(await dialog.count(), 0);
      } else {
        await dialog.getByText(new RegExp(friend.note)).waitFor();
      }
      return {lists: 2};
    });
  }

  for (const status of [403, 503]) {
    await run('list-' + status + '-manual-reload', async ({page, seed, hold, enter, previewTap, empty, full}) => {
      await seed();
      const latest = hold(list);
      await enter();
      await previewTap();
      await latest(failure(status));
      await page.locator('.team-error[role=alert]').waitFor();
      await empty();
      // The failed preview tap must not be replayed even if the same friend returns.
      await page.locator('.friend-list').getByRole('button', {name: '새로고침'}).tap();
      await full();
      return {lists: 3};
    });
  }

  await run('session-error-and-retry', async ({page, state, seed, hold, guard, enter, empty, fresh}) => {
    await seed();
    const hidden = await guard();
    const session = hold(me);
    await enter();
    await session(failure(503));
    await page.getByRole('heading', {name: '연결을 확인해 주세요'}).waitFor();
    await empty();
    state.items = [replacement];
    await page.getByRole('button', {name: '다시 시도', exact: true}).tap();
    await fresh();
    await hidden();
    return {lists: 3};
  });

  await run('account-switch', async ({state, seed, hold, guard, enter, fresh}) => {
    await seed();
    const hidden = await guard();
    const session = hold(me);
    await enter(); // A's list already returned. B must get a separate, viewer-checked read.
    state.actor = {...account, id: 'user-b', displayName: '여름'};
    state.items = [replacement];
    await session({json: state.actor});
    await fresh();
    await hidden();
    return {lists: 3};
  });

  await run('rapid-navigation', async ({state, hold, guard, enter, teams, fresh}) => {
    const hidden = await guard();
    const late = hold(list);
    await enter();
    await teams();
    state.items = [replacement];
    await enter();
    await fresh();
    await late(undefined, true); // The browser may already have aborted this request.
    await fresh();
    await hidden();
    return {lists: 2};
  });

  await run('expired-preview-and-slow-list', async ({page, seed, guard, hold, enter, count, frames, full}) => {
    await seed();
    await page.clock.fastForward(12_500);
    const hidden = await guard();
    const latest = hold(list);
    await enter();
    await page.locator('.friends-loading').waitFor();
    await page.clock.fastForward(12_500);
    await frames();
    assert.equal(count(list), 2, 'Polling restarted an outstanding read');
    await hidden();
    await latest();
    await full();
    return {lists: 2};
  }, true);

  console.log(JSON.stringify({
    bundle: html.match(/\/assets\/(index-[^"]+\.js)/)?.[1], engine: useWebKit ? 'webkit' : 'chrome',
    version: browser.version(), viewport, synthetic: true, results,
  }, null, 2));
} finally {
  await browser.close();
}
