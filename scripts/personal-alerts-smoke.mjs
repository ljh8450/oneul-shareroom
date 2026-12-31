// node scripts/personal-alerts-smoke.mjs <playwright-core/index.mjs> <output directory> [--webkit] [dist]
import assert from 'node:assert/strict';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const apple = process.argv.includes('--webkit');
const browser = apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
const dist = resolve(process.argv.slice(4).find(arg => arg !== '--webkit') || 'frontend/dist');
const out = resolve(process.argv[3]);
mkdirSync(out, {recursive:true});
const day = '2030-06-14', origin = 'https://qa.invalid';
const at = time => day + 'T' + time + ':00+09:00';
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12,'0');
const results = [], errors = [];
try {
  for (const width of apple ? [390,320] : [360,1366]) {
    const mobile = width < 640;
    const page = await browser.newPage({viewport:{width,height:mobile ? 844 : 930},
      userAgent:apple ? 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1' : undefined,
      hasTouch:mobile, isMobile:mobile, serviceWorkers:'block', locale:'ko-KR', timezoneId:'America/Los_Angeles'});
    page.setDefaultTimeout(5500);
    await page.clock.setFixedTime(new Date(at('08:00')));
    await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
    const events = [], tasks = [], templates = [], writes = [];
    let entries = [], reminder = null, fail = true;
    page.on('pageerror', error=>errors.push(String(error)));
    await page.route('**/*', route=>{
      const req = route.request(), {pathname:path, origin:host} = new URL(req.url());
      const json = (data,status=200)=>route.fulfill({status,json:data});
      if (host !== origin) return route.abort();
      if (req.isNavigationRequest() || /^\/(assets|icons)\//.test(path))
        return route.fulfill({path:resolve(dist,req.isNavigationRequest()?'index.html':path.slice(1))});
      if (path==='/api/me') return json({id:'qa',displayName:'지우',today:day,timeZone:'Asia/Seoul'});
      if (path==='/api/csrf') return json({headerName:'X-CSRF-TOKEN',token:'qa'});
      if (path==='/api/today') return json({date:day,events,tasks,meetings:[],unplannedTasks:[],progress:{total:tasks.length,done:0}});
      if (path==='/api/planner/events') {
        events.push({...req.postDataJSON(),id:uuid(1),version:1});
        return json(events.at(-1),201);
      }
      if (path==='/api/planner/events/'+uuid(1) && req.method()==='PUT') {
        Object.assign(events[0],req.postDataJSON(),{version:events[0].version+1});
        return json(events[0]);
      }
      if (path==='/api/planner/tasks') {
        tasks.push({...req.postDataJSON(),id:uuid(2),version:1,completedAt:null});
        return json(tasks.at(-1),201);
      }
      if (path.startsWith('/api/planner/reminders/')) {
        const body = req.postDataJSON();
        writes.push({path,...body});
        if (fail) {fail=false;return json({},503);}
        reminder={id:uuid(3), ...body, status:body.enabled?'PENDING':'DISABLED'};
        return json(reminder);
      }
      if (path.startsWith('/api/planner/reminder-targets/PERSONAL_EVENT/'))
        return json({title:events[0].title,anchor:events[0].startsAt,targetType:'PERSONAL_EVENT',targetId:uuid(1),reminder});
      if (path==='/api/planner/routine-templates') {
        if (req.method()==='GET') return json({items:templates});
        const body = req.postDataJSON();
        templates.push({...body,id:uuid(4),version:1,isDefault:false,items:[{...body.items[0],id:uuid(5)}]});
        return json(templates[0],201);
      }
      if (path==='/api/planner/routine-default') {
        templates[0].isDefault=true;
        return json(req.postDataJSON());
      }
      if (path.endsWith('/routine')) {
        if (req.method()==='PUT') entries = [{...templates[0].items[0], id:uuid(6), version:1,position:0,status:'PENDING'}];
        return json({date:day,templateId:entries.length?uuid(4):null,entries});
      }
      if (path.endsWith('/items/'+uuid(5)+'/reminder')) {
        const body=req.postDataJSON();
        Object.assign(templates[0].items[0],body);
        templates[0].version++;
        entries[0].startsLocalTime=body.startsLocalTime;
        return json(templates[0]);
      }
      if (path.endsWith('/candidates')) return json({reflection:null,candidates:[]});
      if (path.includes('/weeks/')) return json({days:[]});
      if (path.startsWith('/api/ai/')) return json([]);
      return json({items:[]});
    });
    const btn = (name,scope=page) => scope.getByRole('button',{name,exact:true});
    const dialog = page.getByRole('dialog');
    const quick = dialog.getByRole('combobox',{name:'개인 알림'});
    const label = (name,scope=dialog) => scope.getByLabel(name,{exact:true});
    const shot = async name => {
      await page.mouse.move(0,0);
      await page.screenshot({path:resolve(out,name+'-'+width+'.png'),animations:'disabled'});
      const overflow = await page.evaluate(()=>Math.max(document.documentElement.scrollWidth-innerWidth,
        ...[...document.querySelectorAll('dialog,.reminder-form,.routine-alarms,.routine-alarm-inputs')].map(el=>el.scrollWidth-el.clientWidth)));
      results.push({name,width,overflow});
      assert.ok(overflow<=1, JSON.stringify(results.at(-1)));
    };
    try {
      await page.goto(origin+'/today');
      await btn('개인 약속 추가').click();
      await label('개인 약속 제목').fill('독서 모임');
      await quick.selectOption('60');
      await dialog.getByRole('alert').waitFor();
      assert.ok(await btn('저장',dialog).isDisabled());
      await quick.selectOption('30');
      if (apple) await dialog.getByText('홈 화면에 추가한 앱에서 알림을 켜세요.').waitFor();
      await shot('create-event');
      await btn('저장',dialog).click();
      await btn('알림만 다시 시도').waitFor();
      await shot('retry');
      await btn('알림만 다시 시도').click();
      await btn('독서 모임 편집').waitFor();
      assert.equal(events.length,1);
      assert.deepEqual(writes[0],writes[1]);
      assert.equal(writes[0].remindAt,'2030-06-13T23:30:00.000Z');
      await btn('개인 알림 설정').click();
      const form = page.locator('.reminder-form');
      await btn('10분 미루기').click();
      await form.getByText(/08:40/).waitFor();
      await btn('시작 시각').click();
      await btn('시각 변경').click();
      await form.getByText(/09:00/).waitFor();
      await form.evaluate(el=>el.scrollIntoView({block:'center'}));
      await shot('reminder');
      await btn('이 항목 알림 끄기').click();
      await form.getByText('알림 꺼짐',{exact:true}).waitFor();
      assert.equal(writes.at(-1).enabled,false);
      assert.equal(writes.at(-1).remindAt,null);
      await btn('독서 모임 편집').click();
      assert.equal(await quick.inputValue(),'');
      await quick.selectOption('10');
      await btn('저장',dialog).click();
      await dialog.waitFor({state:'hidden'});
      assert.equal(events.length,1);
      assert.equal(events[0].version,2);
      assert.equal(writes.at(-1).remindAt,'2030-06-13T23:50:00.000Z');
      await form.waitFor({state:'hidden'});
      await btn('할 일 추가').click();
      await label('할 일 제목').fill('원고 정리');
      assert.equal(await quick.count(),0);
      await btn('당일 18시',dialog).click();
      await quick.selectOption('10');
      await btn('저장',dialog).click();
      await dialog.waitFor({state:'hidden'});
      assert.ok(writes.at(-1).path.includes('/TASK/'));
      assert.equal(writes.at(-1).remindAt,'2030-06-14T08:50:00.000Z');
      if (mobile) {
        const tools = page.locator('.today-tools:not([open]) summary');
        if (await tools.isVisible()) await tools.click();
        await page.locator('button[data-view="루틴"]').click();
      }
      await btn('루틴 만들기').click();
      const create = page.getByRole('form',{name:'루틴 만들기'});
      await label('루틴 이름',create).fill('기본 하루');
      await label('항목 이름',create).fill('영어 읽기');
      assert.ok(await label('시작할 때 알림',create).isDisabled());
      await label('시작 시각 (서울)',create).fill('09:30');
      await label('시작할 때 알림',create).check();
      await create.evaluate(el=>el.scrollIntoView({block:'center'}));
      await shot('create-routine');
      await btn('루틴 저장').click();
      await create.waitFor({state:'hidden'});
      assert.equal(templates[0].items[0].remindAtStart,true);
      await page.locator('#routine-default').selectOption(uuid(4));
      await page.locator('.routine-summary time').waitFor();
      await page.locator('.routine-alarms summary').click();
      const template = page.getByRole('form',{name:'영어 읽기 시작 알림'});
      await label('시작 시각 (서울)',template).fill('10:00');
      await label('시작 시각 (서울)',template).focus();
      const trigger = template.locator('.field-assist-trigger');
      await trigger.waitFor();
      assert.ok((await trigger.boundingBox()).y >= (await template.locator('legend').boundingBox()).y
        + (await template.locator('legend').boundingBox()).height, 'AI 버튼이 루틴 이름을 가리지 않음');
      await template.evaluate(el=>el.scrollIntoView({block:'center'}));
      await shot('routine-default');
      await label('시작할 때 알림',template).uncheck();
      await btn('시각과 알림 저장',template).click();
      await page.locator('.routine-summary time').filter({hasText:'10:00'}).waitFor();
      assert.equal(templates[0].items[0].remindAtStart,false);
      console.log('PASS',width,'event + task lead, retry, snooze, off, routine time and recurring opt-in');
    } catch (failure) {
      await page.screenshot({path:resolve(out,'failure-'+width+'.png')});
      console.error(errors);
      throw failure;
    } finally { await page.close(); }
  }
  assert.deepEqual(errors,[]);
} finally {
  writeFileSync(resolve(out,'results.json'),JSON.stringify({results,errors},null,2));
  await browser.close();
}
