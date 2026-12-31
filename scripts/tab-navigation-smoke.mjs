// Run against a built frontend. All network responses are local test fixtures.
import assert from 'node:assert/strict';
import { resolve, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { setTimeout as sleep } from 'node:timers/promises';

const { chromium, webkit } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core');
const dist = resolve(process.argv[2] ?? fileURLToPath(new URL('../frontend/dist', import.meta.url)));
const baseline = process.argv.includes('--baseline');
const browser = process.argv.includes('--webkit') ? await webkit.launch() : await chromium.launch({ channel: 'chrome' });
const page = await browser.newPage({ viewport: {width: 390, height: 844}, serviceWorkers: 'block' });
const origin = 'http://localhost:43915';
page.setDefaultTimeout(5000);
const errors = [];
page.on('pageerror', error => errors.push(error.message));
const account = {id: 'user-a', displayName: '가을', today: '2026-12-24', timeZone: 'Asia/Seoul'};
const teamId = '124c2232-5509-494b-9209-37793a7131ba';
const friendId = '8eb61f2f-b4bf-45cd-b9ea-056396cf96da';
const delay = 180;
let session = account, sessionDelay = delay, failSession = false;
let previousOwner;
let rev = 1;
const calls = [];
await page.route('**/*', async route => {
  const {origin: host, pathname} = new URL(route.request().url());
  if (host !== origin) return route.abort();
  if (!pathname.startsWith('/api/')) {
    const path = resolve(dist, pathname.startsWith('/assets/') || pathname.startsWith('/icons/')
      ? pathname.slice(1) : 'index.html');
    assert.ok(path.startsWith(dist + sep));
    return route.fulfill({path});
  }
  const call = {pathname, start: performance.now()};
  calls.push(call);
  const fixtures = {
    '/api/me': session,
    '/api/teams': {items: [{id: teamId, name: (previousOwner ?? session?.displayName) + '의 팀 ' + rev, role: 'LEADER'}]},
    '/api/friends': {viewer: session?.id, items: [{id: friendId, status: 'FRIEND', displayName: '겨울'}]},
    '/api/inbox/unread-count': {viewer: session?.id, notices: 0, interactions: 1},
    '/api/interactions': {viewer: session?.id, items: [{id: 'item', eventId: 'chat', kind: 'FRIEND',
      label: '겨울', scopeId: friendId, unread: true, happenedAt: '2026-12-24T09:00:00Z'}]},
    '/api/notices': {items: [], unreadCount: 0},
    '/api/csrf': {headerName: 'X-CSRF-TOKEN', token: 'fixture'},
    '/api/interactions/item/read/chat': {},
    ['/api/friends/' + friendId + '/chat']: {viewer: session?.id, items: [], nextCursor: null},
    '/api/today': {date: account.today, timeZone: account.timeZone, meetings: [], unplannedTasks: [],
      tasks: [{id: 'prep', title: '읽을 거리', capturedDate: account.today, version: 1}],
      events: [{id: 'event', title:'개인 약속', startsAt: '2026-12-24T09:00:00Z'}], progress: {total: 0, done: 0}},
    '/api/planner/reminders': {items: [{id: 'one', title: '약속 알림', enabled: true, status: 'PENDING',
      remindAt: '2050-12-24T09:00:00Z', targetType: 'PERSONAL_EVENT'}]},
  };
  if (pathname === '/api/teams') previousOwner = undefined;
  const sessionRequest = pathname === '/api/me';
  const status = sessionRequest ? (failSession ? 503 : session ? 200 : 401) : pathname in fixtures ? 200 : 404;
  await sleep(sessionRequest ? sessionDelay : delay);
  call.end = performance.now();
  await route.fulfill({status, json: fixtures[pathname] ?? {}});
});

const nav = path => page.locator('.workspace-nav a[href="' + path + '"]');
const tabs = [
  ['/teams', '.team-row', ['/api/teams']],
  ['/friends', '.friend-contact', ['/api/friends']],
  ['/inbox', '.inbox-open', ['/api/notices', '/api/interactions']],
  ['/notifications', '.alert-link', ['/api/teams', '/api/planner/reminders']],
  ['/today', '.planner-event-title', ['/api/today']],
];

async function measure([path, selector, endpoints]) {
  const offset = calls.length;
  const elapsed = await nav(path).evaluate(async (link, selector) => {
    const start = performance.now();
    link.click();
    while (!document.querySelector(selector)?.getClientRects().length) {
      if (performance.now() - start > 5000) throw new Error('Not visible: ' + selector);
      await new Promise(requestAnimationFrame);
    }
    await new Promise(requestAnimationFrame);
    return Math.round(performance.now() - start);
  }, selector);
  const reads = calls.slice(offset);
  const me = reads.find(c => c.pathname === '/api/me');
  assert.ok(me?.end, 'Session must be verified before showing the destination');
  for (const endpoint of endpoints) {
    const requests = reads.filter(c => c.pathname === endpoint);
    assert.equal(requests.length, 1, endpoint + ' should be requested once');
    if (!baseline) assert.ok(requests[0].start < me.end, endpoint + ' must overlap the session check');
  }
  return elapsed;
}

try {
  await page.goto(origin + '/today');
  await page.locator('.consent-close').click();
  await page.locator('.planner-event-title').waitFor();
  const timings = Object.fromEntries(tabs.map(([path]) => [path, []]));
  const start = calls.length;
  for (let round = 1; round <= 3; round++) {
    rev = round;
    for (const tab of tabs) {
      timings[tab[0]].push(await measure(tab));
      if (tab[0] === '/teams') await page.getByText('가을의 팀 ' + round, {exact: true}).waitFor();
    }
  }
  const median = numbers => [...numbers].sort((a,b) => a-b)[Math.floor(numbers.length / 2)];
  const badgeReads = calls.slice(start).filter(c => c.pathname === '/api/inbox/unread-count').length;
  console.log(JSON.stringify({delay, timings, medianMs: median(Object.values(timings).flat()), badgeReads}));
  if (!baseline) {
    assert.equal(badgeReads, 6);
    await page.locator('.today-tools summary').click();
    await page.locator('[data-view="내 준비"]').click();
    await page.locator('.today-preparations .preparation-toggle[aria-expanded="false"]').click();
    const memo = page.getByRole('textbox', {name: '개인 메모'});
    await memo.fill('아직 저장하지 않은 메모');
    failSession = true;
    await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
    await page.getByText('연결을 확인해 주세요').waitFor();
    failSession = false;
    await page.getByRole('button', {name: '다시 시도'}).click();
    await memo.waitFor();
    assert.equal(await memo.inputValue(), '아직 저장하지 않은 메모');
    sessionDelay = 650;
    await nav('/teams').click();
    await sleep(300);
    assert.equal(await page.locator('.team-row').count(), 0, 'Do not render unconfirmed data');
    await nav('/friends').click({timeout: 300});
    await page.locator('.friend-contact').waitFor();
    assert.equal(await page.locator('.team-row').count(), 0);
    sessionDelay = delay;
    failSession = true;
    await nav('/teams').click();
    await page.getByText('연결을 확인해 주세요').waitFor();
    failSession = false;
    rev++;
    await page.getByRole('button', {name: '다시 시도'}).click();
    await page.getByText('가을의 팀 ' + rev, {exact: true}).waitFor();
    await page.locator('.team-row').click();
    await page.getByRole('heading', {name: '팀을 열 수 없어요'}).waitFor();
    assert.ok(!calls.some(c => c.pathname.startsWith('/api/teams/' + teamId + '/')));
    await page.goBack();
    await page.getByText('가을의 팀 ' + rev, {exact: true}).waitFor();
    await nav('/inbox').click();
    await page.locator('.inbox-open').click();
    await page.getByRole('dialog', {name: '친구 채팅'}).waitFor();
    assert.equal(new URL(page.url()).hash, '#chat-' + friendId);
    await page.goBack();
    await page.locator('.inbox-open').waitFor();
    await nav('/friends').click();
    await page.locator('.friend-contact').waitFor();
    sessionDelay = 450;
    previousOwner = account.displayName;
    session = {...account, id: 'user-b', displayName: '여름'};
    await nav('/teams').click();
    await sleep(300);
    assert.equal(await page.locator('.team-row').count(), 0);
    await page.getByText('여름의 팀 ' + rev, {exact: true}).waitFor();
    assert.equal(await page.getByText(/가을의 팀/).count(), 0);
    session = null;
    await nav('/today').click();
    await page.getByText(/로그인 시간이 만료/).waitFor();
    assert.equal(await page.locator('.planner-event-title').count(), 0);
    console.log('PASS draft recovery, unverified reads hidden, rapid navigation, retry, revoked team, chat link, back, account switch and expiry');
  }
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
