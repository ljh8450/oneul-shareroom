// node scripts/compact-preparation-smoke.mjs <playwright-core/index.mjs> <output> [--before <dist>] [--webkit]
import assert from 'node:assert/strict';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
mkdirSync(out, {recursive:true});
const before = process.argv.indexOf('--before');
const apple = process.argv.includes('--webkit');
const browser = apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
const dist = resolve(before > 0 ? process.argv[before + 1] : 'frontend/dist');
const variant = before > 0 ? 'before' : 'after';
const day = '2026-12-26', clock = day + 'T09:00:00+09:00';
const origin = 'https://qa.invalid';
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0');
const teams = ['토요 독서 모임','서비스 기획팀','동네 러닝'].map((name,i) => ({id:uuid(i+1),name,role:'MEMBER'}));
const sample = [
  ['토론 질문 2개 정리',0,'10:00','인상 깊은 문장과 연결해 보기'],
  ['발표 자료 검토',1,'11:30'],
  ['다음 책 후보 찾기',0,'12:00'],
  ['공원 집결 장소 확인',2,'13:00'],
  ['참여자 의견 정리',1,'14:00','지난주 설문 결과 참고'],
  ['모임 사진 공유',2,'16:30'],
  ['회의록 초안 검토',1,'17:30'],
  ['간식 수량 확인',0,null],
  ['주말 코스 답사 일정 조율',2,'2027-01-02T10:00'],
  ['다음 모임에서 함께 읽을 부분과 각자 준비해 올 질문 목록을 정리해서 공유하기',0,'2026-12-28T09:00'],
];
const results = [];
try {
  for (const width of apple ? [390] : [320,390,1366]) {
    const height = width === 320 ? 640 : 844;
    const mobile = width < 640;
    const page = await browser.newPage({viewport:{width,height}, isMobile:mobile, hasTouch:mobile,
      serviceWorkers:'block', locale:'ko-KR', timezoneId:'Asia/Seoul', deviceScaleFactor:width === 390 ? 2 : 1});
    const errors = [];
    page.on('pageerror',e => errors.push(e.message));
    page.setDefaultTimeout(8500);
    await page.clock.setFixedTime(new Date(clock));
    await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
    const tasks = sample.map(([title,group,time,memo],i) => ({
      id:uuid(100+i), title, memo:memo || null, version:1, capturedDate:day, plannedDate:null,
      dueAt:time && (time.includes('T') ? time : day+'T'+time)+':00+09:00', completedAt:i === 2 ? clock : null,
      source:{teamId:teams[group].id, meetingId:uuid(10+group), preparationId:uuid(20+i), meetingStatus:'SCHEDULED'}
    }));
    let fail = 0;
    const writes = [];
    await page.route('**/*',route => {
      const req = route.request(), url = new URL(req.url()), path = url.pathname;
      const json = (data,status=200) => route.fulfill({json:data,status});
      if (url.origin !== origin) return route.abort();
      if (req.isNavigationRequest() || /^\/(assets|icons)\//.test(path))
        return route.fulfill({path:resolve(dist,req.isNavigationRequest() ? 'index.html' : path.slice(1))});
      if (path === '/api/me') return json({id:'qa',displayName:'지우',today:day,timeZone:'Asia/Seoul'});
      if (path === '/api/csrf') return json({headerName:'X-CSRF-TOKEN',token:'test'});
      if (path === '/api/teams') return json({items:teams});
      if (path === '/api/today') return json({date:day,meetings:[],events:[],tasks,unplannedTasks:[],
        progress:{total:tasks.length,done:tasks.filter(t => t.completedAt).length}});
      if (path.startsWith('/api/today/tasks/')) {
        const task = tasks.find(t => path.endsWith(t.id));
        if (req.method() === 'PATCH') {
          const body = req.postDataJSON();
          writes.push(body);
          if (fail) {
            const status = fail;
            fail = 0;
            if (status === 409) { task.version++; task.memo = '다른 기기 메모'; }
            return json({},status);
          }
          if (body.expectedVersion !== task.version) return json({},409);
          if ('memo' in body) task.memo = body.memo;
          else task.completedAt = body.isCompleted ? clock : null;
          task.version++;
        }
        return json(task);
      }
      if (path.endsWith('/routine')) return json({date:day,entries:[],templates:[]});
      if (path.endsWith('/candidates')) return json({reflection:null,candidates:[]});
      if (path.includes('/weeks/')) return json({days:[]});
      if (path.startsWith('/api/ai/')) return json([]);
      return json({items:[]});
    });
    const prep = page.locator('.today-preparations');
    const row = prep.getByRole('article',{name:tasks[0].title,exact:true});
    const toggle = row.getByRole('button',{name:tasks[0].title,exact:true});
    const check = row.getByRole('checkbox',{name:'완료',exact:true});
    const note = row.getByRole('textbox',{name:'개인 메모'});
    const shot = name => page.screenshot({path:resolve(out,'prep-'+name+(width===390?'':'-'+width)+'.png'),animations:'disabled'});
    const fits = () => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth &&
      [...document.querySelectorAll('.today-preparations .today-item')].every(el => el.scrollWidth <= el.clientWidth+1));
    await page.goto(origin+'/today');
    if (mobile) {
      if (before < 0) await page.locator('.today-tools summary').click();
      await page.getByRole('button',{name:'내 준비',exact:true}).click();
    }
    await row.waitFor();
    await row.getByText(teams[0].name,{exact:true}).waitFor();
    await page.evaluate(async () => {await document.fonts.ready; window.scrollTo({top:0,behavior:'instant'});});
    await shot(variant);
    const stats = await prep.locator('.today-item').evaluateAll((els,mobile) => {
      const rows = els.map(el => el.getBoundingClientRect());
      const bottom = mobile ? document.querySelector('.workspace-nav').getBoundingClientRect().top : innerHeight;
      return {top:rows[0].top, bottom, visible:rows.filter(r => r.top >= 0 && r.bottom <= bottom).length,
        heights:rows.map(r => Math.round(r.height))};
    }, mobile);
    results.push({width,height,...stats});
    console.log(variant,width,stats);
    if (before < 0) {
      assert.ok(await fits());
      assert.equal(await prep.getByRole('textbox').count(),0);
      assert.equal(await prep.getByRole('checkbox').count(),tasks.length);
      assert.equal(await toggle.getAttribute('aria-expanded'),'false');
      assert.ok(stats.heights[1] <= 72);
      if (width === 390) assert.ok(stats.visible >= 5);
      assert.equal(await row.locator('time').innerText(),'10:00');
      assert.equal(await prep.locator('time').last().innerText(),'12.28 09:00');
      await prep.getByText('2027.01.02 10:00').waitFor();
      await prep.getByText('기한 미정').waitFor();
      for (const el of [row.locator('label.today-check'),toggle]) {
        const box = await el.boundingBox();
        assert.ok(box.width >= 44 && box.height >= 44);
      }
      await toggle.click();
      await note.waitFor();
      await row.getByText('개인 알림',{exact:true}).waitFor();
      await row.getByRole('link',{name:'출처 회차 열기'}).waitFor();
      await row.getByRole('button',{name:/같은 회차의 다음 준비/}).waitFor();
      assert.ok(await fits());
      await shot('open');
      await note.fill('저장 전 메모');
      await toggle.click();
      assert.equal(await note.count(),0);
      await row.getByText('메모 작성 중').waitFor();
      assert.equal(writes.length,0);
      const following = prep.getByRole('article').nth(1);
      const secondTop = await following.evaluate(el => el.getBoundingClientRect().top + scrollY);
      await check.click();
      await row.getByRole('status').filter({hasText:'완료로 표시했어요.'}).waitFor({state:'attached'});
      assert.equal(await toggle.getAttribute('aria-expanded'),'false');
      assert.ok(await check.isChecked());
      assert.ok(Math.abs(await following.evaluate(el => el.getBoundingClientRect().top + scrollY) - secondTop) < 1);
      assert.equal(await row.locator('.preparation-title').evaluate(el=>getComputedStyle(el).textDecorationLine),'line-through');
      assert.equal(await row.locator('.preparation-meta').evaluate(el=>getComputedStyle(el).textDecorationLine),'none');
      await toggle.press('Enter');
      assert.equal(await note.inputValue(),'저장 전 메모');
      assert.equal(writes.length,1);
      assert.deepEqual(writes[0],{isCompleted:true,expectedVersion:1});
      const save = row.getByRole('button',{name:'메모 저장'});
      fail = 503;
      await save.click();
      await row.getByRole('alert').waitFor();
      await toggle.click();
      assert.ok(await row.getByRole('alert').isVisible());
      await toggle.click();
      assert.equal(await note.inputValue(),'저장 전 메모');
      await save.click();
      await row.getByText('메모를 저장했어요.').waitFor();
      assert.equal(tasks[0].memo,'저장 전 메모');
      await toggle.click();
      fail = 409;
      await check.click();
      const retry = row.getByRole('button',{name:'내 변경 다시 적용'});
      await retry.waitFor();
      assert.equal(await toggle.getAttribute('aria-expanded'),'false');
      await page.waitForFunction(el => el === document.activeElement, await retry.elementHandle(), {timeout:3000});
      await retry.click();
      await row.getByRole('status').filter({hasText:'완료를 해제했어요.'}).waitFor({state:'attached'});
      assert.ok(!await check.isChecked());
      await toggle.press('Space');
      assert.equal(await note.inputValue(),'다른 기기 메모');
      assert.ok(await fits());
    }
    assert.deepEqual(errors,[]);
    await page.close();
    console.log('PASS',width);
  }
  writeFileSync(resolve(out,variant+'.json'),JSON.stringify(results,null,2)+'\n');
} finally { await browser.close(); }
