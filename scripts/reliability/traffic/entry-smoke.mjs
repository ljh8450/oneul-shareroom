// Intercept every request. Only per-page, synthetic browser contexts are used.
import assert from 'node:assert/strict';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(resolve(process.env.SHAREROOM_PLAYWRIGHT_MODULE)).href : 'playwright-core');
const browser = await chromium.launch({ channel: 'chrome' });
const dist = resolve('frontend/dist');
const origin = 'https://qa.invalid';
const date = '2026-12-25';
const account = id => ({ id, displayName: '시험' + id, today: date, timeZone: 'Asia/Seoul' });
const day = id => ({ date, timeZone: 'Asia/Seoul', meetings: [], tasks: [], unplannedTasks: [],
  events: [{ id: 'abc', title: '개인일정' + id, startsAt: date + 'T00:00:00Z', endsAt: null, version: 1 }],
  progress: { total: 0, done: 0 } });

async function run(mode, start = '/today') {
  const page = await browser.newPage({ viewport: {width: 1280, height: 850}, serviceWorkers: 'block' });
  page.setDefaultTimeout(5000);
  let actor = 'A';
  const pending = Promise.withResolvers();
  const gate = Promise.withResolvers();
  const calls = [], errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/*', async route => {
    const req = route.request();
    const {origin: host, pathname: path, searchParams} = new URL(req.url());
    if (host !== origin) return route.abort();
    if (!path.startsWith('/api/')) {
      const file = resolve(dist, /^\/(assets|icons)\//.test(path) ? path.slice(1) : 'index.html');
      assert.ok(file.startsWith(dist + sep));
      return route.fulfill({path: file});
    }
    const opt = req.headers()['x-include-today'] === '1';
    calls.push(path + (opt ? '+day' : ''));
    if (path === '/api/me' && opt && mode !== 'old') {
      if (mode === 'offline') return route.abort();
      if (mode === 'failure') return route.fulfill({status: 503, json: {}});
      if (mode === 'denied') return route.fulfill({status: 401, json: {}});
      if (mode === 'delayed') {
        pending.resolve();
        await gate.promise;
        return route.fulfill({json: {account: account('A'), viewer: 'A', day: day('A')}});
      }
      return route.fulfill({json: {account: account(actor), viewer: mode === 'mismatch' ? 'B' : actor, day: day(actor)}});
    }
    const json = {
      '/api/me': account(actor),
      '/api/today': day(actor),
      '/api/inbox/unread-count': { viewer: actor, notices: 0, interactions: 0 },
      '/api/today/live-stages': { items: [] },
      '/api/ai/jobs': [],
      '/api/ai/planner-targets': [],
      '/api/files': { items: [], nextCursor: null },
      '/api/planner/routine-templates': { items: [] },
      ['/api/planner/days/' + date + '/routine']: { date, templateId: null, entries: [],
        ...(mode !== 'old' && searchParams.get('includeTemplates') === '1' ? {templates:[]} : {}) },
      ['/api/planner/reflections/' + date + '/candidates']: { reflection: null, candidates: [] },
      ['/api/planner/weeks/' + date]: { days: [] },
      '/api/friends/entry': {account: account(actor), viewer: actor, items: []},
    }[path];
    return route.fulfill({status: json ? 200 : 404, json: json ?? {}});
  });
  const core = () => calls.filter(p => ['/api/me', '/api/me+day', '/api/today', '/api/friends/entry'].includes(p));
  const visible = id => page.getByText('개인일정' + id, { exact: true }).first().waitFor({state: 'attached'});
  const absent = async id => assert.equal((await page.locator('body').innerHTML()).includes('개인일정' + id), false);
  await page.goto(origin + start);
  if (mode === 'delayed') {
    await pending.promise;
    actor = 'B';
    await page.evaluate(() => dispatchEvent(new StorageEvent('storage', {key: 'shareroom:session-changed'})));
    await visible(actor);
    gate.resolve();
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    await absent('A');
    assert.deepEqual(core(), ['/api/me+day', '/api/me', '/api/today']);
  } else if (mode === 'denied') {
    await page.locator('.auth-layout').waitFor();
    await absent(actor);
    assert.deepEqual(core(), ['/api/me+day']);
  } else if (mode === 'friends') {
    await page.locator('.friend-contact, .chat-heading').first().waitFor();
    assert.deepEqual(core(), ['/api/friends/entry']);
  } else if (mode === 'mismatch' || mode === 'offline') {
    await page.getByText('연결을 확인해 주세요').waitFor();
    await absent(actor);
    assert.deepEqual(core(), ['/api/me+day']);
    actor = 'B';
    await page.evaluate(() => dispatchEvent(new Event('online')));
    await visible(actor);
    await absent('A');
    assert.deepEqual(core(), ['/api/me+day', '/api/me', '/api/today']);
  } else {
    await visible(actor);
    const expected = mode === 'old' ? ['/api/me+day', '/api/today']
      : mode === 'failure' ? ['/api/me+day', '/api/me', '/api/today']
      : mode === 'hash' ? ['/api/me', '/api/today'] : ['/api/me+day'];
    assert.deepEqual(core(), expected);
    if (mode === 'switch') {
      actor = 'B';
      await page.evaluate(() => dispatchEvent(new StorageEvent('storage', {key: 'shareroom:session-changed'})));
      await visible(actor);
      await absent('A');
      assert.deepEqual(core(), [...expected, '/api/me', '/api/today']);
    }
  }
  if (mode === 'new' || mode === 'old') {
    await page.getByText('이 날짜에 준비된 루틴이 없어요.', {exact:true}).waitFor({state:'attached'});
    assert.equal(calls.filter(path=>path.endsWith('/routine')).length,1);
    assert.equal(calls.filter(path=>path.endsWith('/routine-templates')).length,mode==='old' ? 1 : 0);
  }
  assert.deepEqual(errors, []);
  console.log(JSON.stringify({mode, core: core(), calls}));
  await page.close();
}

try {
  for (const mode of ['new', 'old', 'switch', 'delayed', 'denied', 'offline', 'mismatch', 'failure']) await run(mode);
  await run('root', '/');
  await run('hash', '/today#schedule');
  await run('friends', '/friends');
} finally { await browser.close(); }
