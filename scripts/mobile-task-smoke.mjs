import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const dist = resolve('frontend/dist');
const browser = await chromium.launch({ channel: 'chrome', headless: true });
try {
  for (const [width, height, count, live] of [[320, 640, 8, true], [360, 740, 8, true], [390, 844, 8, true], [320, 640, 8], [360, 740, 8], [390, 844, 0], [390, 844, 8], [1366, 900, 8]]) {
    const page = await browser.newPage({ hasTouch: width <= 390, viewport: { width, height }, serviceWorkers: 'block' });
    await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
    page.setDefaultTimeout(3500);
    const date = '2026-12-13';
    const meetings = Array.from({length: count}, (_, i) => ({ id: 'm'+i, teamId: 't'+i, title: '주간 회의', startsAt: date+'T0'+i+':00:00Z' }));
    const tasks = Array.from({length: 4}, (_, i) => ({ id: 'p'+i, title: '개인 할 일 '+i, plannedDate: date, version: 1 }));
    // A task planned for tomorrow is also included today if its deadline is today.
    tasks[0].plannedDate = '2026-12-14';
    tasks[0].dueAt = date+'T21:00:00+09:00';
    const attempts = [];
    const unplanned = { id: 'later', title: '날짜 미정 예시', version: 1 };
    const entries = ['DONE', 'PENDING', 'SKIPPED'].map((status, position) => ({
      id: 'r' + position, status, position, title: '루틴 ' + position, version: 1,
    }));
    const week = first => ({ days: Array.from({ length: 7 }, (_, i) => ({
      date: new Date(Date.UTC(2026, 11, first + i)).toISOString().slice(0, 10), planned: 2, completed: i, routineCompleted: 1,
    })) });
    const events = Array.from({ length: 3 }, (_, i) => ({
      id: 'event' + i, title: '저녁 약속 ' + i, version: 1,
      startsAt: date + 'T23:30:00+09:00', endsAt: '2026-12-14T00:30:00+09:00',
    }));
    await page.route('**/*', route => {
      const url = new URL(route.request().url()), path = url.pathname;
      if (url.hostname !== 'qa.invalid') return route.abort();
      if (path === '/today') return route.fulfill({ path: resolve(dist, 'index.html') });
      if (/^\/assets\/[\w.-]+\.(js|css)$/.test(path)) return route.fulfill({ path: resolve(dist, path.slice(1)) });
      if (path === '/api/planner/tasks') {
        attempts.push([route.request().headers()['idempotency-key'], route.request().postDataJSON()]);
        if (attempts.length === 1) return route.fulfill({status: 503, json: {}});
        return route.fulfill({json: {id:'new', version: 1, ...attempts.at(-1)[1]}});
      }
      const data = {
        '/api/csrf': { token: 'qa', headerName: 'X-CSRF-TOKEN' },
        '/api/me': { id: 'qa', displayName: '테스트', timeZone: 'Asia/Seoul', today: date },
        '/api/teams': { items: meetings.map(m => ({id: m.teamId, name: '독서팀'})) },
        '/api/today/live-stages': { items: live ? [{teamId:'t0',meetingId:'m0',title:'책 3장 독서 토론',stage:{title:'함께 읽는 책 3장',slideIndex:2,slideCount:3}}] : [] },
        '/api/ai/jobs': [],
        '/api/ai/planner-targets': [],
        '/api/files': { items: [] },
        '/api/planner/routine-templates': { items: [] },
        ['/api/planner/days/' + date + '/routine']: { date, templateId: 't', entries },
        ['/api/planner/reflections/' + date + '/candidates']: { reflection: null, candidates: tasks },
        ['/api/planner/weeks/' + date]: week(7),
        '/api/planner/weeks/2026-12-06': week(0),
        '/api/today': { date, meetings, tasks, events, unplannedTasks: [unplanned], progress: {total: 4, done: 0} },
      };
      if (!data[path] && path.startsWith('/api/planner/days/')) return route.fulfill({json: {...data['/api/today'], date: path.split('/').pop()}});
      return route.fulfill({ status: data[path] ? 200 : 404, json: data[path] ?? {} });
    });
    await page.goto('https://qa.invalid/today');
    const button = name => page.getByRole('button', {name, exact: true});
    const add = button('할 일 추가');
    await add.waitFor();
    assert.equal(await add.count(), 1);
    const dates = page.locator('#task-p0 .today-source > span');
    const [planned, due] = await dates.evaluateAll(els => els.map(el => el.getBoundingClientRect().toJSON()));
    assert.ok(due.left - planned.right >= 8 || due.top - planned.bottom >= 2,
      'Planned date and deadline should have space between them');
    assert.ok(due.right <= width && planned.right <= width);
    if (width <= 640) {
      const toggle = button('날짜 이동');
      if (await toggle.isVisible()) await toggle.click();
      const controls = await page.locator('.planner-date-nav').boundingBox();
      assert.ok(controls.width >= width - 100 && controls.height <= 55, 'Date controls should stay in one row');
      if (await toggle.isVisible()) await toggle.click();
    }
    if (live) {
      const stage = page.getByRole('link',{name:/책 3장 독서 토론/});
      await stage.waitFor();
      const title = await stage.locator('strong').boundingBox(), slide = await stage.locator('span').boundingBox();
      assert.ok(title.y + title.height <= slide.y && slide.x + slide.width <= width);
    }
    assert.equal(await button('개인 약속 추가').count(), 1);
    const box = await add.boundingBox(), event = await button('개인 약속 추가').boundingBox();
    console.log({width, count, live, task: box.y, event: event.y});
    const nav = await page.locator('.workspace-nav').boundingBox();
    const bottom = width <= 640 ? nav.y : height;
    assert.ok(box.y >= 0 && box.y + box.height < bottom);
    assert.ok(event.y + event.height < bottom);
    if (width > 768) assert.ok(box.x < event.x && Math.abs(box.y - event.y) < 2);
    if (!live && count && width >= 390) assert.ok((await page.locator('.today-schedule li').first().boundingBox()).y < bottom);
    await page.screenshot({path:resolve(process.argv[3], width+'-'+count+(live?'-live':'')+'.png')});
    if (!live && count && width >= 390) {
      const week = page.getByRole('group', {name:'주간 날짜'});
      const selected = day => week.locator('button[aria-pressed=true] time[datetime="'+day+'"]').waitFor();
      await selected(date);
      await button('한 주 뒤로 이동').click();
      await selected('2026-12-20');
      await button('한 주 전으로 이동').click();
      await selected(date);
      await week.locator('time[datetime="2026-12-12"]').click();
      await selected('2026-12-12');
      await button('오늘로').click();
      await selected(date);
      await add.waitFor();
    }
    const choose = async view => {
      const tools = page.locator('.today-tools:not([open]) summary');
      if (await tools.isVisible()) await tools.click();
      await button(width > 640 ? view + ' 바로가기' : view).click();
      await page.waitForFunction(view => {
        if (innerWidth <= 640) return document.querySelector('.mobile-views').dataset.current === view;
        const target = document.activeElement;
        const rect = target.getBoundingClientRect();
        return target.closest('[data-view-anchor]')?.dataset.viewAnchor === view
          && rect.top >= document.querySelector('.mobile-views').getBoundingClientRect().bottom
          && rect.top < innerHeight;
      }, view);
    };
    if (width <= 640) {
      assert.equal(await page.locator('.today-tasks .today-check:visible').count(), 3);
      assert.equal(await page.locator('.schedule-line time:visible').count(), 3);
      const task = page.locator('.today-tasks article').first();
      const disclosure = task.locator('.task-disclosure');
      await disclosure.click();
      await task.getByRole('button', {name:'개인 할 일 0 공유', exact:true}).waitFor();
      await task.getByRole('button', {name:'개인 할 일 0 편집', exact:true}).waitFor();
      await disclosure.click();
      await page.locator('.overview-reflection').click();
      await page.locator('#reflection-heading').waitFor();
      await button('모아보기').click();
      await page.locator('.planner-body[data-overview]').waitFor();
      await page.locator('.today-schedule .overview-link').click();
    }
    await page.locator('.schedule-line').last().waitFor();
    const time = page.locator('.schedule-line').last().locator('time');
    assert.equal(await time.first().innerText(), '23:30');
    assert.match(await time.last().innerText(), /2026.*12.*14/);
    await choose('할 일');
    const tasksView = page.getByRole('region', { name: '할 일', exact: true });
    await button('완료 0').click();
    assert.equal(await tasksView.getByRole('article').count(), 0);
    await button('남은 일 4').click();
    assert.equal(await tasksView.getByRole('article').count(), 4);
    await tasksView.locator('.jump-unplanned').click();
    await page.locator('#unplanned-heading:focus').waitFor();
    assert.equal(await tasksView.getByRole('article').count(), 5);
    await choose('루틴');
    const routine = page.getByRole('region', { name: '반복 루틴' });
    await routine.getByRole('button', { name: '남은 일 1' }).click();
    assert.equal(await routine.getByRole('listitem').count(), 1);
    await routine.getByText('루틴 1', { exact: true }).waitFor();
    await routine.getByRole('button', { name: '건너뜀 1' }).click();
    await routine.getByText('루틴 2', { exact: true }).waitFor();
    await choose('회고');
    await button('이월 후보 4개').click();
    await page.getByRole('checkbox', { name: '개인 할 일 0', exact: true }).check();
    const move = button('회고 저장하고 1개 옮기기');
    if (width <= 640) {
      for (const control of [move, button('루틴')]) {
        assert.ok(await control.evaluate(el => {
          const b = el.getBoundingClientRect();
          return el.contains(document.elementFromPoint(b.x + b.width / 2, b.y + b.height / 2));
        }), 'Scroll controls must remain usable');
      }
    }
    await button('이월 날짜 변경 2026-12-14').click();
    await page.locator('#reflection-target:focus').waitFor();
    await choose('통계');
    await button('이전 주').click();
    await page.locator('.weekly-stats time[datetime="2026-11-30"]').waitFor();
    await button('선택한 주로').click();
    await page.locator('.weekly-stats time[datetime="2026-12-13"]').waitFor();
    await choose('AI 초안');
    const search = page.getByRole('searchbox', { name: '수정할 항목 찾기' });
    await search.fill('저녁 약속 2');
    const results = page.locator('.target-results');
    assert.equal(await results.getByRole('radio').count(), 1);
    await results.getByRole('radio', { name: '일정 · 저녁 약속 2' }).check();
    await search.fill('없는 항목');
    await page.getByText(/선택한 항목은 일정 · 저녁 약속 2/).waitFor();
    await button('검색 지우고 전체 보기').click();
    assert.equal(await results.getByRole('radio').count(), 8);
    assert.ok(await results.getByRole('radio', { name: '일정 · 저녁 약속 2' }).isChecked());
    await choose('일정');
    await button('개인 약속 추가').click();
    await button('닫기').click();
    assert.ok(await button('개인 약속 추가').evaluate(e => e === document.activeElement));
    await add.click();
    await button('닫기').click();
    assert.ok(await add.evaluate(e => e === document.activeElement));
    await button('다음 날짜').click();
    await page.locator('time.today-date[datetime="2026-12-14"]').waitFor();
    await add.click();
    const input = page.getByLabel('할 일 제목', {exact: true});
    await input.fill('책 읽기');
    const checkSave = async phase => {
      if (width > 390) return;
      const save = button('저장');
      assert.ok(await save.evaluate(el => {
        const box = el.getBoundingClientRect(), dialog = el.closest('dialog').getBoundingClientRect();
        return box.top >= Math.max(0, dialog.top) && box.bottom <= Math.min(innerHeight, dialog.bottom)
          && el.contains(document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2));
      }), phase + ' save button clipped at ' + width);
      if (width === 320) await page.screenshot({path:resolve(process.argv[3], width+'-'+phase+'.png')});
    };
    // Reduced touch viewport, not a physical keyboard.
    if (width <= 390) {
      await page.setViewportSize({width, height: width === 320 ? 280 : width === 360 ? 320 : 390});
      await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve(true)))));
    }
    await checkSave('entry');
    await button('저장').click();
    await page.locator('dialog [role=alert]').first().waitFor();
    await checkSave('retry');
    assert.equal(await input.inputValue(), '책 읽기');
    await button('저장').click();
    await page.locator('dialog.planner-editor').waitFor({state:'hidden'});
    assert.equal(attempts.length, 2);
    assert.ok(attempts[0][0]);
    assert.deepEqual(attempts[0], attempts[1]);
    assert.equal(attempts[1][1].plannedDate, '2026-12-14');
    await page.close();
  }
} finally {
  await browser.close();
}
