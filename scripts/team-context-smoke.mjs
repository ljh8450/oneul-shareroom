import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

// node scripts/team-context-smoke.mjs <playwright-core/index.mjs> <output-directory>
const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const dist = resolve('frontend/dist');
const browser = await chromium.launch({ channel: 'chrome', headless: true });
try {
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block' });
  await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
  page.setDefaultTimeout(5000);
  const date = '2026-12-13';
  const at = date + 'T00:00:00Z';
  let teams = ['수학팀', '독서팀'];
  let calls = 0, writes = 0, denied = 403;
  const entries = teams.map((_, i) => ({ teamId: 't' + i, id: 'm' + i, title: '주간 회의', startsAt: at }));
  const notices = entries.map(({ id, teamId }, i) => ({ teamId, id: 'n' + i, meetingId: id,
    title: '시간 변경', body: '바뀐 시간을 확인해 주세요.', createdAt: at, readAt: null }));
  let items = notices;
  let user = 'qa';
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    if (url.hostname !== 'qa.invalid') return route.abort();
    const path = url.pathname;
    if (['/today', '/inbox'].includes(path)) return route.fulfill({ path: resolve(dist, 'index.html') });
    if (/^\/assets\/[\w.-]+\.(js|css)$/.test(path)) return route.fulfill({ path: resolve(dist, path.slice(1)) });
    if (path === '/api/teams') {
      calls++;
      if (!teams) return route.fulfill({ status: 503, json: {} });
      return route.fulfill({ json: { items: teams.map((name, i) => ({ id: 't' + i, name })) } });
    }
    if (path.endsWith('/read')) {
      writes++;
      items = items.slice(1);
      return route.fulfill({ status: denied, json: {} });
    }
    const data = {
      '/api/csrf': { token: 'qa', headerName: 'X-CSRF-TOKEN' },
      '/api/me': { id: user, displayName: '테스트', timeZone: 'Asia/Seoul', today: date },
      '/api/interactions': { viewer: user, items: [] },
      '/api/inbox/unread-count': { viewer: user, notices: items.length, interactions: 0 },
      '/api/today': { date, meetings: entries, tasks: [], events: [], unplannedTasks: [], progress: { total: 0, done: 0 } },
      '/api/notices': url.searchParams.has('cursor')
        ? { items: [{ ...notices[0], id: 'older', title: '지난 공지' }], nextCursor: null, unreadCount: 2 }
        : { items, nextCursor: 'next', unreadCount: items.length },
    };
    return route.fulfill({ status: data[path] ? 200 : 404, json: data[path] ?? {} });
  });
  const button = name => page.getByRole('button', { name, exact: true });
  const capture = name => page.screenshot({ path: resolve(process.argv[3], name + '.png'), fullPage: true });
  for (const route of ['today', 'inbox']) {
    calls = 0;
    await page.goto('https://qa.invalid/' + route);
    const rows = page.locator(route === 'today' ? '.today-schedule li' : '.notice-row');
    await rows.nth(1).getByText('독서팀', { exact: true }).waitFor();
    assert.equal(calls, 1);
    assert.equal(writes, 0);
    for (const [i, name] of teams.entries()) {
      const row = rows.nth(i);
      const description = await row.locator('a,button').first().getAttribute('aria-describedby');
      assert.equal((await page.locator('#' + description.split(' ')[0]).textContent()).trim(), name);
      if (route === 'inbox') assert.match(await row.innerText(), /발행/);
    }
    await capture(route);
  }
  teams = ['수학팀', '문학팀'];
  await button('지난 알림 더 보기').click();
  await page.getByText('지난 공지').waitFor();
  await page.getByText('문학팀').waitFor();
  assert.equal(await page.getByText('독서팀').count(), 0);
  assert.equal(writes, 0);
  teams = ['모임', '모임'];
  await button('알림함 새로고침').click();
  await page.getByText(/같은 이름의 팀/).first().waitFor();
  teams = null;
  await button('알림함 새로고침').click();
  await page.getByText('팀 이름 확인 불가').first().waitFor();
  for (denied of [403, 404]) {
    await button('회차 열기').first().click();
    await page.waitForFunction(n => document.querySelectorAll('.notice-row').length === n, denied === 403 ? 1 : 0);
  }
  assert.equal(writes, 2);
  user = 'other';
  teams = ['새 팀'];
  await page.reload();
  await page.getByText('아직 받은 알림이 없어요').waitFor();
  assert.equal(await page.locator('.notice-row').count(), 0);
  assert.doesNotMatch(await page.locator('body').innerText(), /문학팀|독서팀|수학팀/);
  console.log('PASS team context, pagination, rename, duplicates, outage, 403/404 and account change');
} finally {
  await browser.close();
}
