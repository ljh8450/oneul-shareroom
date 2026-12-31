import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

// node scripts/preparation-jump-smoke.mjs <playwright-core/index.mjs> <output-directory>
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
  entries.push({ id: 'm2', teamId: 't1', title: '주간 회의', startsAt: at });
  const tasks = [0,1,2,3].map(i => ({id:'p'+i, title:'개인 할 일 '+i, plannedDate:date, version:1}));
  for (const [id, teamId, meetingId] of [['a','t1','m1'], ['b','t0','m0'], ['c','t1','m1'], ['d','t0','m1']]) {
    tasks.push({ id, title:'담은 준비 '+id, capturedDate:date, version:1,
      source: {teamId, meetingId, meetingStatus:'SCHEDULED', preparationId:id} });
  }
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
      '/api/today': { date, meetings: entries, tasks, events: [], unplannedTasks: [], progress: { total: 0, done: 0 } },
      '/api/notices': url.searchParams.has('cursor')
        ? { items: [{ ...notices[0], id: 'older', title: '지난 공지' }], nextCursor: null, unreadCount: 2 }
        : { items, nextCursor: 'next', unreadCount: items.length },
    };
    return route.fulfill({ status: data[path] ? 200 : 404, json: data[path] ?? {} });
  });
  const button = name => page.getByRole('button', { name, exact: true });
  await page.goto('https://qa.invalid/today');
  const two = button('내 목록에 담은 준비 2건');
  await two.waitFor();
  assert.equal(await page.getByRole('button',{name:/내 목록에 담은 준비/}).count(),2);
  assert.equal(await page.locator('.today-schedule li').last().getByRole('button').count(),0);
  const labels = await two.evaluate(el => el.getAttribute('aria-describedby').split(' ').map(id => document.getElementById(id).textContent));
  assert.deepEqual(labels.slice(0,2), ['독서팀', '주간 회의']);
  assert.equal(labels[2], '09:00');
  assert.match(await two.evaluate(el => document.getElementById(el.getAttribute('aria-describedby')
    .split(' ')[2]).querySelector('time').getAttribute('aria-label')), /09:00.*서울/);
  const heights = await page.locator('.today-schedule li').evaluateAll(rows => rows.map(row => row.getBoundingClientRect().height));
  console.log('Meeting row heights', heights);
  assert.equal(heights[1], heights[2]);
  await page.screenshot({path:resolve(process.argv[3],'schedule.png')});
  await two.click();
  const expectFocus = id => page.waitForFunction(target => document.activeElement.id === target, 'task-' + id, {timeout:3000});
  const toggle = id => page.locator('#task-' + id + ' .preparation-toggle');
  await expectFocus('a');
  assert.equal(await toggle('a').getAttribute('aria-expanded'), 'false');
  await toggle('a').click();
  await page.locator('#task-a textarea').fill('작성 중');
  await button('같은 회차의 다음 준비 (1/2)').click();
  await expectFocus('c');
  assert.equal(await toggle('c').getAttribute('aria-expanded'), 'false');
  await toggle('c').click();
  await button('같은 회차의 첫 준비 (2/2)').click();
  await expectFocus('a');
  assert.equal(await toggle('a').getAttribute('aria-expanded'), 'true');
  assert.equal(await page.locator('#task-a textarea').inputValue(),'작성 중');
  await page.screenshot({path:resolve(process.argv[3],'focus.png')});
  const tools = page.locator('.today-tools:not([open]) summary');
  if (await tools.isVisible()) await tools.click();
  await button('일정').click();
  await button('내 목록에 담은 준비 1건').click();
  await expectFocus('b');
  entries.splice(1, 1);
  tasks[4].source = null;
  tasks[4].memo = '보존한 메모';
  await page.reload();
  await page.locator('.today-tools summary').click();
  await button('내 준비').click();
  await page.locator('#task-a').waitFor();
  await toggle('a').click();
  assert.equal(await page.locator('#task-a textarea').inputValue(),'보존한 메모');
  assert.equal(await page.locator('#task-a a').count(),0);
  await button('일정').click();
  assert.equal(await two.count(),0);
  console.log('PASS matching, focus, draft, missing source');
} finally { await browser.close(); }
