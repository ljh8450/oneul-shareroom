// node scripts/remaining-day-smoke.mjs <playwright-core/index.mjs> <output> [--webkit] [--dist <build>]
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]), build = process.argv.indexOf('--dist');
const dist = resolve(build < 0 ? 'frontend/dist' : process.argv[build+1]);
mkdirSync(out, {recursive:true});
const origin = 'https://qa.invalid', day = '2026-12-26', tomorrow = '2026-12-27';
const id = n => '11111111-1111-4111-8111-' + String(n).padStart(12,'0');
const account = {id:id(1), displayName:'지우', today:day, timeZone:'Asia/Seoul'};
const team = {id:id(2), name:'토요 독서 모임', role:'LEADER'};
const apple = process.argv.includes('--webkit');
const browser = apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
try {
  for (const width of apple ? [390] : [390,320,1366]) {
    const mobile = width < 641;
    const page = await browser.newPage({viewport:{width,height:width===320?640:844},deviceScaleFactor:width===390?2:1,
      isMobile:mobile,hasTouch:mobile,serviceWorkers:'block',locale:'ko-KR',timezoneId:'America/Los_Angeles'});
    page.setDefaultTimeout(7500);
    await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
    await page.clock.setFixedTime(new Date(day+'T09:00:00+09:00'));
    const errors = [], writes = [];
    page.on('pageerror',e=>errors.push(e.message));
    const tasks = [{id:id(3),title:'토론 질문 2개 정리',capturedDate:day,version:1,dueAt:day+'T05:00:00Z',
      memo:'개인 메모는 제외',source:{teamId:team.id,meetingId:id(4),meetingStatus:'SCHEDULED'}}];
    const entries = [['09:30','영어 책 10쪽 읽기'],['21:00','하루 돌아보기'],['09:00','어제 복습','DONE'],
      ['08:00','아침 산책','SKIPPED']].map(([startsLocalTime,title,status],position)=>({
        id:id(5+position),title,position,startsLocalTime,status:status || 'PENDING',version:1,
        quantity:null,progressMemo:'루틴 개인 기록',recentMemo:null,recentDate:null}));
    let failed=false, reads=0, events=[];
    const routine = '/api/planner/days/'+day+'/routine';
    await page.route('**/*', route => {
      const req=route.request(), url=new URL(req.url()), p=url.pathname;
      if(url.origin!==origin) return route.abort();
      if(req.isNavigationRequest() || /^\/(assets|icons)\//.test(p)){
        const path = resolve(dist,req.isNavigationRequest()?'index.html':p.slice(1));
        assert.ok(path.startsWith(dist+sep));
        return route.fulfill({path});
      }
      const send=(json,status=200)=>route.fulfill({json,status});
      if(p==='/api/me') return send(account);
      if(p==='/api/teams') return send({items:[team]});
      if(p==='/api/inbox/unread-count') return send({viewer:account.id,notices:0,interactions:0});
      if(p==='/api/csrf') return send({token:'test',headerName:'X-CSRF-TOKEN',viewer:account.id});
      if(p==='/api/today') return send({date:day,meetings:[],events,tasks,unplannedTasks:[],progress:{total:1,done:0}});
      if(p==='/api/today/panels') return send({},404);
      if(p==='/api/planner/days/'+tomorrow) return send({date:tomorrow,meetings:[],events:[],tasks:[],unplannedTasks:[],progress:{total:0,done:0}});
      if(req.method()!=='GET' && /^\/api\/(today|planner)\b/.test(p)) writes.push(p);
      if(p===routine){
        reads++;
        return failed ? send({},503) : send({date:day,templateId:id(10),entries,templates:[]});
      }
      if(p.endsWith('/routine')) return send({date:tomorrow,templateId:null,entries:[],templates:[]});
      if(p.startsWith(routine+'-entries/') && req.method()==='PATCH'){
        const item=entries.find(e=>p.endsWith(e.id));
        item.status=req.postDataJSON().status;
        item.version++;
        return send(item);
      }
      if(p==='/api/today/tasks/'+id(3) && req.method()==='PATCH'){
        tasks[0].completedAt=req.postDataJSON().isCompleted ? day+'T00:04:00Z' : null;
        tasks[0].version++;
        return send(tasks[0]);
      }
      if(p.endsWith('/candidates')) return send({reflection:null,candidates:[]});
      if(p.includes('/weeks/')) return send({days:[]});
      if(p.startsWith('/api/ai/')) return send([]);
      return send({items:[]});
    });
    const schedule = page.locator('.today-schedule');
    const preview = schedule.locator('.remaining-preview');
    const rows = preview.locator('button.remaining-row');
    // These fixture changes replace the document. Let sibling panels finish their
    // intercepted reads first so WebKit does not abort them during navigation.
    async function reloadFixture() {
      await page.waitForLoadState('networkidle');
      await page.reload();
    }
    const view = async name => {if(mobile) await page.locator('button[data-view="'+name+'"]').click();};
    const focus = target => page.waitForFunction(id=>document.activeElement.id===id,target,{timeout:3000});
    const fit = async () => assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth &&
      [...document.querySelectorAll('.remaining-row')].every(el=>el.scrollWidth<=el.clientWidth+1 && el.getBoundingClientRect().height>=44)));
    await page.goto(origin+'/today');
    await preview.getByText('3건',{exact:true}).waitFor();
    assert.deepEqual(await preview.locator('time').allTextContents(),['09:30','14:00','21:00']);
    assert.deepEqual(await rows.locator('strong').allTextContents(),[entries[0].title,tasks[0].title,entries[1].title]);
    assert.doesNotMatch(await preview.innerText(),/어제 복습|아침 산책|개인 메모|루틴 개인 기록/);
    await rows.first().getByText('30분 뒤').waitFor();
    await rows.nth(1).getByText(team.name).waitFor();
    await fit();
    await page.screenshot({path:resolve(out,'remaining-'+width+'.png'),animations:'disabled'});
    if(width===390) {
      const nav=await page.locator('.workspace-nav').boundingBox(), box=await schedule.boundingBox();
      assert.ok(box.y+box.height<=nav.y);
    }
    assert.deepEqual(writes,[]);
    await view('루틴');
    const panel=page.getByRole('region',{name:'반복 루틴'});
    await panel.getByRole('button',{name:/^완료/}).first().click();
    await view('일정');
    await rows.first().press('Enter');
    await focus('routine-'+id(5));
    await panel.getByRole('button',{name:entries[0].title+' 완료 전환'}).click();
    await panel.getByText('오늘 루틴을 저장했어요.').waitFor();
    await view('일정');
    await preview.getByText('2건',{exact:true}).waitFor();
    await rows.first().click();
    await focus('task-'+id(3));
    const prep=page.locator('#task-'+id(3));
    await prep.getByRole('checkbox',{name:'완료'}).click();
    await prep.locator('[role=status]').filter({hasText:'완료로 표시했어요.'}).waitFor({state:'attached'});
    await view('일정');
    await preview.getByText('1건',{exact:true}).waitFor();
    assert.equal(await rows.locator('strong').innerText(),entries[1].title);
    assert.deepEqual(writes,[routine+'-entries/'+id(5),'/api/today/tasks/'+id(3)]);
    assert.equal(reads,1,'The preview must reuse the routine query');

    failed=true;
    await reloadFixture();
    const retry = schedule.getByRole('button',{name:/루틴을 불러오지/});
    await retry.waitFor();
    await fit();
    await retry.click();
    await focus('routine-heading');
    failed=false;
    await panel.getByRole('button',{name:'루틴 다시 불러오기'}).click();
    await panel.getByText(entries[1].title,{exact:true}).waitFor();
    await view('일정');
    await preview.getByText('1건',{exact:true}).waitFor();
    await page.getByRole('button',{name:'다음 날짜',exact:true}).click();
    await schedule.getByText('예정된 일정이 없어요.',{exact:true}).waitFor();
    assert.equal(await preview.count(),0);

    tasks[0].completedAt=null;
    tasks[0].dueAt=tomorrow+'T04:00:00+09:00';
    tasks[0].title='긴제목확인'.repeat(20);
    entries[0].status='PENDING';
    entries[0].startsLocalTime=null;
    await page.getByRole('button',{name:'오늘로',exact:true}).click();
    await preview.getByText('3건',{exact:true}).waitFor();
    assert.deepEqual(await rows.locator('strong').allTextContents(),[entries[1].title,tasks[0].title,entries[0].title]);
    await rows.nth(1).getByText('12.27').waitFor();
    await fit();
    await page.screenshot({path:resolve(out,'dates-'+width+'.png'),animations:'disabled'});
    entries[2].status='PENDING';
    await reloadFixture();
    await preview.getByText('4건 중 첫 3건').waitFor();
    assert.equal(await rows.count(),3);
    events=[{id:id(90),title:'회의 참석',startsAt:day+'T15:00:00+09:00',version:1}];
    await reloadFixture();
    await schedule.getByText('회의 참석').waitFor();
    assert.equal(await preview.count(),0);
    events=[];
    entries.forEach(entry=>entry.status='DONE');
    tasks[0].completedAt=day+'T00:04:00Z';
    await reloadFixture();
    await schedule.getByText(/시작 시간이 있는 개인 약속/).waitFor();
    assert.equal(await preview.count(),0);
    assert.deepEqual(errors,[]);
    await page.close();
    console.log('PASS',width,'Seoul order, filter and focus, save, no extra read, failure and retry, day change, long title, schedule');
  }
} finally {await browser.close();}
