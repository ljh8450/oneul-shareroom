// node scripts/planner-dashboard-smoke.mjs <playwright-core/index.mjs> <output> [dist] [--webkit]
import assert from 'node:assert/strict';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const output = resolve(process.argv[3]);
const dist = resolve(process.argv.slice(4).find(arg => !arg.startsWith('--')) ?? 'frontend/dist');
const apple = process.argv.includes('--webkit');
const origin = 'https://planner.invalid';
const today = '2026-12-30', yesterday = '2026-12-29', monday = '2026-12-28';
const now = today + 'T07:00:00Z';
const uuid = n => '10000000-1234-4567-8888-' + String(n).padStart(12, '0');
const account = { id: uuid(1), displayName: '수연', today, timeZone: 'Asia/Seoul' };
const dayAt = (date, n) => new Date(Date.parse(date) + n * 86400000).toISOString().slice(0, 10);
const button = (scope, name) => scope.getByRole('button', { name, exact: true });

function fixture(size) {
  const count = { empty: 0, normal: 3, many: 40 }[size];
  const notes = new Map(), days = new Map();
  const requests = [], writes = [], errors = [];
  let session = null, failRead = false, failSave = false, failTask = false;
  function day(date) {
    if (days.has(date)) return days.get(date);
    const length = !count || date > today ? 0 : date === today ? count : size === 'many' ? 7 : 2;
    const tasks = Array.from({ length }, (_, i) => ({
      id: uuid(100 + i), title: ['다음 주 발표 자료 정리', '독서 모임 질문 준비', '일기 한 줄 쓰기'][i] ?? '독서 기록 ' + i,
      plannedDate: date, capturedDate: null, source: null, dueAt: null, memo: null, version: 1,
      completedAt: i % 3 === 1 ? date + 'T01:00:00Z' : null,
    }));
    const events = Array.from({ length: Math.min(length, size === 'many' ? 18 : 2) }, (_, i) => ({
      id: uuid(200 + i), title: ['도서관에서 공부', '민지와 저녁 약속'][i] ?? '스터디 미팅 ' + i,
      startsAt: date + 'T' + String(1 + i % 10).padStart(2, '0') + ':00:00Z', endsAt: null, memo: null, version: 1,
    }));
    const result = { date, timeZone: account.timeZone, tasks, events, meetings: [], unplannedTasks: [],
      progress: { total: tasks.length, done: tasks.filter(task => task.completedAt).length } };
    days.set(date, result);
    return result;
  }
  if (count) {
    for (let i = 1; i <= (size === 'many' ? 29 : 2); i++) {
      const date = dayAt(today, -i);
      notes.set(date, { note: i === 1 ? '오전 집중이 잘 됐다.' : '오늘 할 일을 조금씩 나눠서 마쳤다.',
        targetDate: dayAt(date, 1), scheduleIds: [], movedTaskIds: [], movedTasks: [] });
    }
  }
  function summary(date) {
    const { events, progress } = day(date);
    return { date, ...progress, schedules: events.length, firstTitle: events[0]?.title ?? null,
      routineCompleted: progress.total ? 1 : 0, focusSeconds: progress.total ? 2100 : 0,
      reflection: notes.has(date) ? { note: notes.get(date).note, updatedAt: now } : null };
  }
  async function route(route) {
    const req = route.request();
    const { origin: host, pathname: path } = new URL(req.url());
    if (host !== origin) return route.abort();
    if (!path.startsWith('/api/')) {
      const file = resolve(dist, /^\/(assets|icons)\//.test(path) ? path.slice(1) : 'index.html');
      assert.ok(file.startsWith(dist + sep));
      return route.fulfill({ path: file });
    }
    requests.push(path);
    const json = (json, status = 200) => route.fulfill({ status, json });
    if (path === '/api/me') return json(account);
    if (path === '/api/csrf') return json({ token: 'qa', headerName: 'X-CSRF-TOKEN', viewer: account.id });
    if (path === '/api/today') return json(day(today));
    if (path === '/api/study/timer' || path === '/api/study/me') {
      if (req.method() === 'POST') {
        const { minutes, action } = req.postDataJSON();
        if (action === 'START') session = { id: uuid(40), minutes, remainingSeconds: minutes * 60, paused: false, taskId: null };
      }
      return json({ now, date: today, session, goal: { version: 1, daily: 120, minutes: {} },
        week: [0,0,0,0,0,0,2100], taskSeconds: {}, focusSeconds: 2100 });
    }
    const dashboard = path.match(/^\/api\/planner\/dashboard\/(week|month)\/([\d-]+)$/);
    if (dashboard) {
      if (req.headers()['x-expected-account'] !== account.id) errors.push('Missing X-Expected-Account');
      if (req.method() !== 'GET') errors.push('Unexpected period write');
      if (failRead) { failRead = false; return json({ code: 'SERVER_ERROR' }, 503); }
      const [, period, date] = dashboard;
      const start = period === 'week' ? dayAt(date, -((new Date(date).getUTCDay() + 6) % 7)) : date.slice(0, 7) + '-01';
      const last = new Date(start);
      if (period === 'month') last.setUTCMonth(last.getUTCMonth() + 1, 0);
      const rows = Array.from({ length: period === 'week' ? 7 : last.getUTCDate() }, (_, i) => summary(dayAt(start, i)));
      return json({ viewer: account.id, period, start, end: rows.at(-1).date, days: rows });
    }
    const date = path.match(/\/(\d{4}-\d{2}-\d{2})/)?.[1] ?? today;
    if (path.endsWith('/routine')) return json({ date, entries: [], templateId: null, templates: [] });
    if (path.includes('/days/')) return json(day(date));
    if (path.endsWith('/candidates')) return json({ reflection: notes.get(date) ?? null, candidates: [] });
    if (path.includes('/weeks/')) {
      const first = dayAt(date, -((new Date(date).getUTCDay() + 6) % 7));
      return json({ days: Array.from({ length: 7 }, (_, i) => {
        const row = summary(dayAt(first, i));
        return { date: row.date, planned: row.total, completed: row.done, routineCompleted: row.routineCompleted };
      }) });
    }
    if (path.startsWith('/api/planner/tasks') && ['POST', 'PUT'].includes(req.method())) {
      if (req.headers()['x-expected-account'] !== account.id) errors.push('Missing task account');
      if (failTask) { failTask = false; return json({ code: 'SERVER_ERROR' }, 503); }
      const { plannedDate, title, memo, dueAt } = req.postDataJSON();
      const target = day(plannedDate);
      const existing = target.tasks.find(task => task.id === path.split('/').at(-1));
      const task = existing ?? { id: uuid(470), capturedDate: null, source: null, completedAt: null, version: 0 };
      Object.assign(task, { plannedDate, title, memo, dueAt, version: task.version + 1 });
      if (!existing) { target.tasks.push(task); target.progress.total++; }
      return json(task, existing ? 200 : 201);
    }
    if (path.includes('/reflections/') && req.method() === 'PUT') {
      const body = req.postDataJSON();
      writes.push({ date, body, key: req.headers()['idempotency-key'], owner: req.headers()['x-expected-account'] });
      if (failSave) { failSave = false; return json({ code: 'SERVER_ERROR' }, 503); }
      notes.set(date, { ...body, movedTaskIds: [], movedTasks: [] });
      return json(notes.get(date));
    }
    if (path.startsWith('/api/ai/')) return json([]);
    return json({ items: [] });
  }
  return { route, errors, requests, writes, failNextRead() { failRead = true; },
    failNextSave() { failSave = true; }, failNextTask() { failTask = true; } };
}

mkdirSync(output, { recursive: true });
const engine = apple ? 'webkit' : 'chrome';
const browser = apple ? await webkit.launch() : await chromium.launch({ channel: 'chrome' });
const report = [];
try {
  for (const [width, height] of [[390,844],[1366,900],[320,640],[768,1024]]) {
    for (const size of ['normal', 'empty', 'many']) {
      const prefix = engine + '-' + width + '-' + size;
      const mobile = width < 640;
      const page = await browser.newPage({ viewport: { width, height }, isMobile: mobile, hasTouch: mobile,
        serviceWorkers: 'block', locale: 'ko-KR', timezoneId: 'Asia/Seoul', reducedMotion: 'reduce' });
      const mock = fixture(size);
      const board = page.locator('.schedule-board');
      const choose = name => button(board, name).click();
      const summary = period => board.getByRole('group', { name: period + ' 요약' });
      const nav = path => page.locator('a[href="/' + path + '"]:visible').first().click();
      const note = page.locator('#reflection-note');
      const dateCell = day => board.locator('.schedule-grid').getByRole('button', { name: new RegExp('^' + day) });
      // Wait for this SPA navigation's requests. A previous networkidle event can
      // already be satisfied when a second date is opened in the same document.
      const pending = new Set();
      page.on('request', request => pending.add(request));
      page.on('requestfinished', request => pending.delete(request));
      page.on('requestfailed', request => pending.delete(request));
      async function settle() {
        for (let i = 0; i < 8; i++) {
          await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
          if (!pending.size) return;
          await Promise.all([...pending].map(async request => (await request.response())?.finished()));
        }
        assert.equal(pending.size, 0);
      }
      async function direct(path) {
        await settle();
        await page.goto('about:blank');
        await page.goto(origin + path);
      }
      const capture = async name => {
        const metrics = await page.evaluate(() => ({ width: innerWidth, scrollWidth: document.documentElement.scrollWidth,
          scrollHeight: document.documentElement.scrollHeight }));
        assert.equal(metrics.width, width, prefix + ' ' + name + ' viewport');
        assert.equal(metrics.scrollWidth, width, prefix + ' ' + name + ' overflow');
        report.push({ prefix, name, ...metrics });
        await page.screenshot({ path: resolve(output, prefix + '-' + name + '.png') });
      };
      page.setDefaultTimeout(12000);
      page.on('pageerror', error => mock.errors.push(page.url() + ' ' + error.message));
      const chunks = [];
      page.on('request', request => { if (request.url().includes('PlannerDashboard-')) chunks.push(request.url()); });
      await page.clock.setFixedTime(new Date(now));
      await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
      await page.route('**/*', mock.route);
      await page.routeWebSocket('**/*', socket => socket.close());
      try {
        await page.goto(origin + '/today');
        await page.locator('.planner-top').waitFor();
        assert.equal(chunks.length, 0);
        assert.ok(!mock.requests.some(path => path.includes('/dashboard/')));
        if (size === 'normal') {
          if (mobile) {
            await page.getByText('오늘 도구', { exact: true }).click();
            await page.locator('button[data-view="루틴"]').click();
            await page.getByRole('region', { name: '반복 루틴' }).waitFor();
            await button(page, '모아보기').click();
          }
          await button(page, '집중 시작').click();
          await button(page, '일시정지').waitFor();
        }
        await nav('planner');
        await summary('주간').waitFor();
        assert.equal(await board.locator('.schedule-grid button').count(), 7);
        assert.ok((await board.locator('.schedule-grid button').first().getAttribute('aria-label')).startsWith(monday));
        assert.equal(await dateCell(today).getAttribute('aria-pressed'), 'true');
        await board.locator('#schedule-selected').waitFor();
        await choose('하루');
        await summary('하루').waitFor();
        await capture('day');
        await choose('주간');
        await capture('week');
        if (size === 'normal') {
          await choose('회고');
          await board.getByRole('region', { name: '주간 회고' }).waitFor();
          await capture('week-review');
          await choose('일정표');
        }
        await choose('월간');
        await summary('월간').waitFor();
        assert.equal(await board.locator('.schedule-grid button').count(), 31);
        await capture('month');
        await choose('통계');
        await board.getByRole('region', { name: '월간 통계' }).waitFor();
        assert.equal(await board.locator('.schedule-grid').count(), 0);
        await capture('stats');
        if (size === 'normal') {
          await board.getByText('완료일 기준 주간 기록').click();
          await board.getByRole('region', { name: '나의 주간 통계' }).waitFor();
          await board.getByText('완료일 기준 주간 기록').click();
        }
        await choose('회고');
        await board.getByRole('region', { name: '월간 회고' }).waitFor();
        assert.equal(await board.locator('.schedule-grid').count(), 0);
        await capture('review');
        if (size === 'normal') {
          await board.getByRole('button', { name: /달력 펼치기/ }).click();
          assert.equal(await board.locator('.schedule-grid button').count(), 31);
          await board.getByRole('button', { name: /달력 접기/ }).click();
          await board.getByText('오전 집중이 잘 됐다.').click();
          await note.waitFor();
          assert.equal(new URL(page.url()).hash, '#date-' + yesterday);
          assert.equal(await note.inputValue(), '오전 집중이 잘 됐다.');
          await note.fill('이번 주에는 아침에 공부하기');
          mock.failNextSave();
          await choose('회고 저장');
          await board.locator('[role=alert]').first().waitFor();
          assert.equal(await note.inputValue(), '이번 주에는 아침에 공부하기');
          await choose('회고 저장');
          await board.getByText('회고를 저장했어요.').waitFor();
          assert.deepEqual(mock.writes[0], mock.writes[1]);
          assert.equal(mock.writes[1].owner, account.id);
          assert.ok(mock.writes[1].key);
          await choose('회고');
          await board.locator('.schedule-results').getByText('이번 주에는 아침에 공부하기').waitFor();
          await choose('일정표');
          await choose('할 일 추가');
          const dialog = page.getByRole('dialog');
          await dialog.waitFor();
          assert.equal(await dialog.locator('input[type=date]').first().inputValue(), yesterday);
          const title = dialog.getByLabel('할 일 제목');
          await title.fill('자료 검토');
          await button(dialog, '저장').click();
          await choose('자료 검토 편집');
          await title.fill('발표 자료 검토');
          mock.failNextTask();
          await button(dialog, '저장').click();
          await dialog.getByRole('alert').first().waitFor();
          assert.equal(await title.inputValue(), '발표 자료 검토');
          await button(dialog, '저장').click();
          await button(board, '발표 자료 검토 편집').waitFor();
          await choose('일정표');
          await summary('월간').getByText('30/62').waitFor();
          await dateCell(today).click();
          await board.locator('#schedule-selected').getByText(/30일/).waitFor();
          await settle();
          const heading = await board.locator('#schedule-selected').boundingBox();
          assert.ok(heading.y + heading.height < height - (mobile ? 72 : 0));
          assert.equal(await board.locator('.schedule-grid button').count(), 31);
          await page.goBack();
          await board.locator('#schedule-selected').getByText(/29일/).waitFor();
          // The heading follows the URL immediately. Wait for the selected day's
          // saved data before reloading so WebKit does not cancel the panel reads.
          await page.waitForFunction(value => document.querySelector('#reflection-note')?.value === value,
            '이번 주에는 아침에 공부하기');
          await settle();
          await page.reload();
          await board.locator('#schedule-selected').getByText(/29일/).waitFor();
          await page.waitForFunction(value => document.querySelector('#reflection-note')?.value === value,
            '이번 주에는 아침에 공부하기');
          await choose('오늘');
          await board.locator('#schedule-selected').getByText(/30일/).waitFor();
          mock.failNextRead();
          await choose('월간');
          await choose('요약 다시 불러오기');
          await summary('월간').waitFor();
          await choose('하루');
          await choose('회고');
          await note.fill('오늘 초안');
          await choose('이전 날짜');
          await board.locator('#schedule-selected').getByText(/29일/).waitFor();
          await note.waitFor();
          assert.equal(await note.inputValue(), '이번 주에는 아침에 공부하기');
          await choose('오늘');
          await board.locator('#schedule-selected').getByText(/30일/).waitFor();
          await note.waitFor();
          assert.equal(await note.inputValue(), '오늘 초안');
          const original = await note.elementHandle();
          const timer = await page.locator('.planner-focus').elementHandle();
          await nav('today');
          await button(page, '일시정지').waitFor();
          await nav('planner');
          await note.waitFor();
          assert.equal(await note.inputValue(), '오늘 초안');
          assert.ok(await original.evaluate(node => node.isConnected));
          assert.ok(await timer.evaluate(node => node.isConnected));
          await choose('회고 저장');
          await board.getByText('회고를 저장했어요.').waitFor();
          assert.equal(mock.writes.at(-1).date, today);
          assert.equal(mock.writes.at(-1).body.note, '오늘 초안');
          await direct('/planner');
          await summary('주간').waitFor();
          await button(board, '도서관에서 공부 편집').click();
          assert.equal(await dialog.getByLabel('개인 약속 제목').inputValue(), '도서관에서 공부');
          await button(dialog, '닫기').click();
          const tools = board.getByRole('combobox', { name: '일정 도구' });
          await tools.selectOption('내 준비');
          await board.getByRole('region', { name: '내 준비', exact: true }).waitFor();
          await tools.selectOption('루틴');
          await board.getByRole('region', { name: '반복 루틴' }).waitFor();
          await choose('일정표');
          await choose('다음 주');
          await summary('주간').waitFor();
          assert.ok((await board.locator('.schedule-grid button').first().getAttribute('aria-label')).startsWith('2027-01-04'));
          await choose('회고');
          await board.getByText('회고는 오늘까지의 날짜에 쓸 수 있어요.').waitFor();
          assert.equal(await note.isVisible(), false);
          await direct('/planner#date-' + yesterday + '-task-' + uuid(470));
          await button(board, '발표 자료 검토 편집').waitFor();
          await direct('/planner#date-' + yesterday + '-event-' + uuid(200));
          await button(board, '도서관에서 공부 편집').waitFor();
          assert.equal(await board.locator('#planner-schedule-heading').innerText(), '29일 일정');
        } else if (size === 'many') {
          await choose('일정표');
          assert.equal(await board.locator('.today-tasks .today-item:visible').count(), 3);
          await board.getByRole('button', { name: /할 일 전체 40건/ }).click();
          assert.equal(await board.locator('.today-tasks .today-item:visible').count(), 40);
        } else {
          await board.getByText(/아직 남긴 기록이 없어요/).waitFor();
        }
        assert.deepEqual(mock.errors, []);
        console.log('PASS', prefix);
      } catch (e) {
        console.error(prefix, page.url(), mock.errors, await page.locator('body').innerText().catch(() => ''));
        await page.screenshot({ path: resolve(output, prefix + '-failure.png') });
        throw e;
      } finally {
        await page.close();
      }
    }
  }
  writeFileSync(resolve(output, engine + '.json'), JSON.stringify(report, null, 2));
} finally {
  await browser.close();
}
