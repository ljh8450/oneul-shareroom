// node scripts/daily-ux-smoke.mjs <playwright-core/index.mjs> <screenshots> [--webkit] [--before <dist>]
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
mkdirSync(out, { recursive: true });
const before = process.argv.indexOf('--before');
const dist = resolve(before > 0 ? process.argv[before + 1] : 'frontend/dist');
const apple = process.argv.includes('--webkit');
const browser = apple ? await webkit.launch() : await chromium.launch({ channel: 'chrome' });
const day = '2026-12-15', tomorrow = '2026-12-16';
const origin = 'https://qa.invalid';
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0');
const teams = ['독서팀', '스터디'].map((name, i) => ({ name, id: uuid(10+i), role: 'MEMBER' }));
const recent = [1, 8].map(n => ({ id: uuid(20+n), title: '주간 모임', status: 'COMPLETED',
  startsAt: '2026-12-0' + n + 'T16:00:00Z' }));
const errors = [];
try {
  for (const width of apple ? [390] : [320, 390, 1366]) {
    const mobile = width < 640;
    const page = await browser.newPage({viewport:{width, height:width === 320 ? 640 : 844},
      timezoneId:'America/Los_Angeles', locale:'ko-KR', serviceWorkers:'block', isMobile:mobile, hasTouch:mobile});
    page.setDefaultTimeout(12000);
    page.on('pageerror', error => errors.push(error.message));
    await page.clock.setFixedTime(new Date(day + 'T16:05:00+09:00'));
    await page.context().addCookies([{ name:'sr_analytics_v1', value:'no', url:origin }]);
    const tasks = teams.map(({id}, i) => ({ id:uuid(30+i), title:'발표 자료 검토', capturedDate:day, version:1,
      dueAt:tomorrow+'T14:00:00+09:00', source:{ teamId:id, meetingId:uuid(40+i), meetingStatus:'SCHEDULED' }}));
    let reads = 0, fail = false, events = [];
    await page.route('**/*', route => {
      const req = route.request(), url = new URL(req.url()), path = url.pathname;
      const json = (data, status=200) => route.fulfill({json:data, status});
      if (url.origin !== origin) return route.abort();
      if (req.isNavigationRequest() || /^\/(assets|icons)\//.test(path)) return route.fulfill({
        path:resolve(dist, req.isNavigationRequest() ? 'index.html' : path.slice(1)) });
      if (path === '/api/me') return json({ id:'qa', displayName:'지우', today:day, timeZone:'Asia/Seoul' });
      if (path === '/api/csrf') return json({ headerName:'X-CSRF-TOKEN', token:'test' });
      if (path === '/api/teams') { reads++; return fail ? json({},503) : json({items:teams}); }
      if (path.endsWith('/meetings')) return json({current:null, recent});
      if (path.startsWith('/api/today/tasks/')) return json(tasks.find(task => path.endsWith(task.id)));
      if (path === '/api/planner/events') {
        events = [{...req.postDataJSON(), id:uuid(45), version:1}];
        return json(events[0], 201);
      }
      if (path === '/api/today' || path === '/api/planner/days/'+tomorrow) {
        const today = path === '/api/today';
        return json({date:today ? day : tomorrow, meetings:[], events, tasks:today ? tasks : [],
          unplannedTasks:[], progress:{total:0,done:0}});
      }
      if (path.endsWith('/routine')) return json({date:day, entries:[], templates:[]});
      if (path.endsWith('/candidates')) return json({reflection:null, candidates:[]});
      if (path.includes('/weeks/')) return json({days:[]});
      if (path.startsWith('/api/ai/')) return json([]);
      return json({items:[]});
    });
    const btn = (name, scope=page) => scope.getByRole('button',{name,exact:true});
    const shot = async name => {
      await page.screenshot({path:resolve(out,name+'-'+width+'.png'), animations:'disabled'});
      const overflow = await page.evaluate(() => Math.max(document.documentElement.scrollWidth-innerWidth,
        ...[...document.querySelectorAll('dialog[open]')].map(el => el.scrollWidth-el.clientWidth)));
      assert.ok(overflow <= 1, name+' overflow '+overflow);
    };
    await page.goto(origin+'/today');
    const prep = page.locator('.today-preparations');
    const first = prep.getByRole('article').first();
    await page.locator('.today-schedule').waitFor();
    await shot('schedule');
    if (mobile) {
      const tools = page.locator('.today-tools:not([open]) summary');
      if (await tools.isVisible()) await tools.click();
      await btn('내 준비').click();
    }
    await first.waitFor();
    await shot('prep');
    console.log(width, 'team reads', reads, 'memo buttons', await btn('메모 저장',prep).count());
    if (before < 0) {
      assert.equal(reads, 1);
      await page.locator('.remaining-title').getByText('2건').waitFor({state:'attached'});
      assert.equal(await page.locator('.remaining-row[data-kind="내 준비"]').count(),2);
      assert.equal(await btn('메모 저장',prep).count(), 0);
      for (const [i, team] of teams.entries()) await prep.getByRole('article').nth(i).getByText(team.name).waitFor();
      await first.locator('.preparation-toggle[aria-expanded="false"]').click();
      await first.getByRole('textbox',{name:'개인 메모',exact:true}).waitFor();
      assert.equal(await btn('메모 저장',first).count(), 0);
    }
    await first.getByLabel('개인 메모').fill('초안');
    assert.ok(await btn('메모 저장',first).isEnabled());
    await btn('발표 자료 검토 공유',first).click();
    await page.locator('#share-team').selectOption(teams[0].id);
    const select = page.locator('#share-meeting');
    await select.selectOption(recent[1].id);
    const options = await select.locator('option').allTextContents();
    console.log(width, options);
    if (before < 0) assert.notEqual(options[1], options[2]);
    await btn('공개 내용 미리 보기').click();
    const review = page.getByRole('region',{name:'팀에 공개할 내용'});
    if (before < 0) assert.match(await review.innerText(),/2026-12-09 01:00/);
    assert.doesNotMatch(await review.innerText(), /초안/);
    await shot('share');
    await btn('다시 선택',page.locator('dialog')).click();
    await btn('닫기',page.locator('dialog')).click();
    assert.equal(await first.getByLabel('개인 메모').inputValue(),'초안');
    if (mobile) await btn('일정').click();
    await btn('개인 약속 추가').click();
    const dialog = page.locator('dialog.planner-editor');
    const start = dialog.getByLabel('시작 시각',{exact:true}), end = dialog.getByLabel('종료 시각 (선택)');
    await dialog.getByLabel('개인 약속 제목').fill('저녁 산책');
    const initial = await start.inputValue();
    await btn('+30분',dialog).click();
    await btn('내일',dialog).click();
    console.log(width, 'start', initial, 'tomorrow', await start.inputValue(), await end.inputValue());
    await shot('duration');
    if (before > 0) { await page.close(); continue; }
    assert.equal(initial,day+'T16:30');
    assert.equal(await end.inputValue(),tomorrow+'T17:00');
    await start.fill(day+'T23:45');
    assert.equal(await end.inputValue(),tomorrow+'T00:15');
    await btn('+1시간',dialog).click();
    await start.fill(day+'T23:30');
    assert.equal(await end.inputValue(),tomorrow+'T00:30');
    await end.fill(day+'T18:40');
    await start.fill(day+'T19:10');
    assert.equal(await end.inputValue(),day+'T18:40');
    assert.ok(await btn('저장',dialog).isDisabled());
    await btn('+30분',dialog).click();
    await btn('저장',dialog).click();
    await dialog.waitFor({state:'hidden'});
    assert.equal(events[0].endsAt, day+'T19:40:00+09:00');
    await btn('저녁 산책 편집').click();
    await start.fill(day+'T19:00');
    assert.equal(await end.inputValue(),day+'T19:40');
    await page.keyboard.press('Escape');
    await btn('할 일 추가').click();
    await dialog.getByLabel('할 일 제목').fill('    ');
    await dialog.locator('#planner-title-error').waitFor();
    assert.ok(await btn('저장',dialog).isDisabled());
    await dialog.getByLabel('할 일 제목').fill('읽을거리 찾기');
    await btn('당일 18시',dialog).click();
    await btn('내일',dialog).click();
    assert.equal(await dialog.getByLabel('기한 (선택)').inputValue(),day+'T18:00');
    await page.keyboard.press('Escape');
    fail = true;
    await page.reload();
    if (mobile) {
      if (before < 0) await page.locator('.today-tools summary').click();
      await btn('내 준비').click();
    }
    await btn('소속 팀 다시 확인',prep).waitFor();
    assert.equal(await prep.getByText(teams[0].name).count(),0);
    fail = false;
    await btn('소속 팀 다시 확인',prep).click();
    await prep.getByText(teams[0].name).waitFor();
    await page.goto(origin+'/today#date-'+tomorrow+'-task-'+tasks[0].id);
    await first.getByText(teams[0].name).waitFor();
    await page.getByRole('heading',{name:'내일',exact:true}).waitFor();
    assert.equal(await prep.getByText('지난 완료').count(),0);
    assert.equal(await prep.locator('.empty-shortcut').count(),0);
    const previousReads = reads;
    await page.goto(origin+'/today#date-'+tomorrow);
    await page.locator('.today-schedule').waitFor();
    await prep.getByRole('article').waitFor({state:'detached'});
    assert.equal(reads, previousReads);
    await page.close();
    console.log('PASS',width);
  }
  assert.deepEqual(errors,[]);
} finally { await browser.close(); }
