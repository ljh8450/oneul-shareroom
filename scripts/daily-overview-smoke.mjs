// node scripts/daily-overview-smoke.mjs <playwright-core/index.mjs> <output directory> [--webkit] [--before]
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
const before = process.argv.includes('--before');
const apple = process.argv.includes('--webkit');
const dist = resolve(before ? out + '/../baseline' : 'frontend/dist');
mkdirSync(out, { recursive:true });
const browser = apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
const origin = 'https://qa.invalid';
const day = '2026-12-15', tomorrow = '2026-12-16';
const at = time => day + 'T' + time + ':00+09:00';
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12,'0');
const team = {id:uuid(1), name:'동네 산책 지도 만들기', role:'MEMBER'};
const meeting = {id:uuid(2), teamId:team.id, title:'산책 지도 최종 점검과 공개 준비', startsAt:at('19:30')};
const events = [
  ['07:00','07:50','아침 수영 강습','수영모와 물병 챙기기'],
  ['09:30','10:00','주간 일정과 우선순위 정리','오전에 꼭 끝낼 일 세 가지만 고르기'],
  ['11:30','12:30','도서관에서 동네 산책길 자료 찾기','지역 자료실에서 옛 지도 확인'],
  ['12:45','13:45','은지와 점심','북카페 창가 자리'],
  ['15:00','16:30','공원에서 시장 입구까지 걷기','안내판 위치 사진으로 남기기'],
  ['17:00','18:00','원고 교정',''],
  ['21:30','22:00','동네 한 바퀴',''],
].map(([start,end,title,memo], i) => ({ id:uuid(10+i), startsAt:at(start), endsAt:at(end), title, memo, version:1 }));
const personal = ['산책 지도 제목 정하기','읽을 책 두 권 예약','언덕길 경사 표시','정류장 위치 확인','메일 답장','사진 백업',
  '다음 주 수영 수업 예약','도서관 반납일 확인','주말 장보기','산책 코스 공유','수영 가방 챙기기','산책화 세탁','창문 열기'];
const prep = ['갈림길 사진에 방향 표시','횡단보도 위치 확인','지도 범례 점검','한 줄 소개 작성','출발점과 도착점 좌표 대조'];
const errors = [];
try {
  for (const width of apple ? [320,390,1366] : [360,1366,320,390,768,1440]) {
    const mobile = width <= 640;
    const height = width === 320 ? 640 : mobile ? 800 : 900;
    const mobileAgent = apple
      ? 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1'
      : 'Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/145.0.0.0 Mobile Safari/537.36';
    const page = await browser.newPage({viewport:{width,height}, hasTouch:mobile, isMobile:mobile,
      userAgent:mobile ? mobileAgent : undefined, serviceWorkers:'block', locale:'ko-KR', timezoneId:'Asia/Seoul'});
    page.on('pageerror', error => {
      console.error(width, page.url(), error.message);
      errors.push(String(error));
    });
    page.setDefaultTimeout(6000);
    await page.clock.setFixedTime(new Date(at('12:00')));
    await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
    let failUndo = false, conflict = false, empty = false, unavailable = false, meetings = [meeting], appointments = events;
    const tasks = personal.map((title,i) => ({id:uuid(100+i), title, version:1, plannedDate:day,
      memo:i === 0 ? '제목은 15자 이내로, 동네 이름 포함' : null, dueAt:i < 2 ? at(i ? '18:00':'15:00') : null,
      completedAt:i > 9 ? at('11:00') : null }));
    const captured = prep.map((title,i) => ({id:uuid(200+i), title, version:1, capturedDate:day, dueAt:meeting.startsAt,
      memo: i ? null : '시장 입구와 도서관 앞 사진부터 확인', completedAt:i===4 ? at('11:30') : null,
      source:{meetingId:meeting.id, teamId:team.id, meetingStatus:'SCHEDULED', preparationId:uuid(300+i)}}));
    const unplanned = [{id:uuid(400),title:'다음 산책로 답사',version:1}];
    const saved = uuid(501);
    let writes = 0;
    await page.route('**/*', route => {
      const req = route.request(), url = new URL(req.url()), path = url.pathname;
      const json = (data,status=200) => route.fulfill({status,json:data});
      if (url.origin !== origin) return route.abort();
      if (req.isNavigationRequest() || /^\/(assets|icons)\//.test(path)) {
        return route.fulfill({path:resolve(dist,req.isNavigationRequest()?'index.html':path.slice(1))});
      }
      if (path === '/api/me') return json({id:'qa',displayName:'지우',today:day,timeZone:'Asia/Seoul'});
      if (path === '/api/usage/events') return route.fulfill({status:204});
      if (path === '/api/csrf') return json({headerName:'X-CSRF-TOKEN',token:'qa'});
      if (path === '/api/teams') return unavailable ? json({},503) : json({items:[team]});
      if (path === '/api/planner/tasks') {
        const task = {...req.postDataJSON(),id:uuid(501+writes++),version:1,completedAt:null};
        (task.plannedDate ? tasks : unplanned).push(task);
        return json(task,201);
      }
      if (path.startsWith('/api/today/tasks/')) {
        const task = [...tasks,...unplanned,...captured].find(t => t.id === path.split('/').at(-1));
        if (!task) return json({},404);
        if (req.method() === 'PATCH') {
          const patch = req.postDataJSON();
          assert.equal(patch.expectedVersion,task.version);
          if (failUndo) { failUndo=false; return json({},503); }
          task.version++;
          if (conflict) { conflict=false; return json({code:'VERSION_CONFLICT'},409); }
          task.completedAt=patch.isCompleted ? at('12:01') : null;
        }
        return json(task);
      }
      if (path === '/api/today' || path === '/api/planner/days/'+tomorrow) {
        const current = path === '/api/today', date = current ? day : tomorrow;
        const items = empty ? [] : [...tasks.filter(t => t.plannedDate===date), ...current ? captured : []]
          .sort((a,b) => Number(!!a.completedAt)-Number(!!b.completedAt));
        return json({date,tasks:items,events:current&&!empty?appointments:[],meetings:current&&!empty?meetings:[],
          unplannedTasks:empty?[]:unplanned,progress:{total:items.length,done:items.filter(t=>t.completedAt).length}});
      }
      if (path.endsWith('/routine')) return json({date:day,entries:[]});
      if (path.endsWith('/candidates')) return json({reflection:null,candidates:[]});
      if (path.includes('/weeks/')) return json({days:[]});
      if (path.startsWith('/api/ai/')) return json([]);
      return json({items:[]});
    });
    const button = name => page.getByRole('button',{name,exact:true});
    const view = name => page.locator('.mobile-views button[data-view="'+name+'"]').click();
    const shot = async label => {
      await page.mouse.move(0,0);
      await page.screenshot({path:resolve(out,label+'-'+width+'.png'),animations:'disabled'});
      assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth),width,label);
    };
    const within = async el => {
      const box=await el.boundingBox();
      const bottom=mobile ? (await page.locator('.workspace-nav').boundingBox()).y : height;
      assert.ok(box && box.y>=0 && box.y+box.height<=bottom+1,JSON.stringify({width,box,bottom}));
      return Math.round(box.y);
    };
    const settle = async () => {
      if (!apple || page.url() === 'about:blank') return;
      // Let React start secondary panel requests and await their completion before leaving the page.
      await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(() => done(true)))));
      await page.waitForLoadState('networkidle');
    };
    const start = async () => {
      await settle();
      await page.goto(origin+'/today');
      await page.locator('.today-schedule').waitFor();
      await settle();
    };
    const preview = page.locator('.meeting-preview');
    const row = page.locator('#task-'+saved);
    const focus = id => page.locator('#task-'+id+':focus').waitFor();
    const add = async choice => {
      await button('할 일 추가').click();
      await page.getByLabel('할 일 제목',{exact:true}).fill('우유 사기');
      if (choice) await button(choice).click();
      if (!choice) await shot('editor');
      await button('저장').click();
      await page.locator('dialog.planner-editor').waitFor({state:'hidden'});
      await page.locator('.today-tasks').waitFor();
    };

    console.log('START',width);
    await start();
    await shot('home');
    if (mobile) await within(button('앱 설치'));
    if (!mobile && !before) {
      const addTask = button('할 일 추가');
      await addTask.hover();
      const contrast = await addTask.evaluate(el => {
        const luminance = color => color.match(/\d+/g).slice(0,3).reduce((sum,n,i) => {
          const c = n/255;
          return sum + [0.2126,0.7152,0.0722][i] * (c<=0.04045 ? c/12.92 : ((c+0.055)/1.055)**2.4);
        },0);
        const style = getComputedStyle(el);
        return (luminance(style.color)+0.05)/(luminance(style.backgroundColor)+0.05);
      });
      assert.ok(contrast >= 4.5, 'Light text contrast on hover');
    }
    const line = page.locator('.today-schedule li[data-kind="meeting"]');
    if (before) {
      console.log('meeting y',Math.round((await page.locator('.today-schedule li').filter({hasText:meeting.title}).boundingBox()).y));
    } else {
      assert.equal(await page.locator('.today-schedule li').count(),8);
      assert.equal(await preview.locator('time').innerText(),'19:30');
      assert.equal(await preview.locator('a').getAttribute('href'),'/teams/'+team.id+'/meetings/'+meeting.id);
      assert.match(await preview.innerText(),/다음 팀 일정/);
      console.log('meeting time y',await within(preview.locator('time')),'action y',await within(preview.locator('button')));
      await preview.getByRole('button',{name:'남은 준비 4건'}).click();
      await focus(captured[0].id);
      const firstPreparation = page.locator('#task-'+captured[0].id);
      const firstCheck = firstPreparation.getByRole('checkbox',{name:'완료'});
      await firstCheck.click();
      await firstPreparation.getByRole('status').filter({hasText:'완료로 표시했어요.'}).waitFor({state:'attached'});
      assert.ok(await firstCheck.isChecked());
      assert.equal(await firstPreparation.locator('.preparation-title').evaluate(el => getComputedStyle(el).textDecorationLine),'line-through');
      await view('일정');
      await preview.getByRole('button',{name:'남은 준비 3건'}).click();
      await focus(captured[1].id);
      await shot('prep');
      await view('일정');
      await line.locator('.preparation-jump').click();
      await focus(captured[1].id);
      await start();
    }
    await add();
    await row.waitFor();
    await shot('saved');
    if (before) {
      console.log('saved task y',Math.round((await row.boundingBox()).y));
      empty=true;
      await start();
      await shot('empty');
      await page.close();
      continue;
    }
    await within(button('저장한 할 일 보기'));
    await button('저장한 할 일 보기').click();
    await focus(saved);
    await within(row.locator('h3'));
    await shot('found');
    await page.locator('.today-tasks .choice-bar button').nth(1).click();
    await row.getByRole('checkbox').click();
    const undo = button('되돌리기');
    await undo.waitFor();
    await within(undo);
    await shot('undo');
    failUndo=true;
    await undo.click();
    await page.locator('.task-undo [role=alert]').waitFor();
    await undo.click();
    await row.waitFor();
    assert.equal(await row.getByRole('checkbox').isChecked(),false);
    await page.locator('.today-tasks .choice-bar button').nth(2).click();
    await page.locator('#task-'+tasks[10].id+' input').click();
    await undo.click();
    await page.locator('#task-'+tasks[10].id+' input:checked').waitFor();
    await page.locator('.today-tasks .choice-bar button').nth(1).click();
    await row.getByRole('checkbox').click();
    await undo.waitFor();
    conflict=true;
    await undo.click();
    await row.getByRole('alert').waitFor();
    assert.equal(await row.getByRole('checkbox').isChecked(),true);
    await add('내일');
    await settle();
    await button('저장한 할 일 보기').click();
    await focus(uuid(502));
    await page.locator('time.today-date[datetime="'+tomorrow+'"]').waitFor({state:'attached'});
    await settle();
    await page.goBack();
    await page.locator('time.today-date[datetime="'+day+'"]').waitFor({state:'attached'});
    await settle();
    await add('날짜 미정');
    await button('저장한 할 일 보기').click();
    await focus(uuid(503));
    captured.forEach(t=>t.completedAt=at('11:59'));
    await start();
    await preview.getByRole('button',{name:'담은 준비 모두 완료'}).click();
    await focus(captured[0].id);
    unavailable=true;
    await start();
    assert.equal(await preview.count(),0);
    await button('팀 이름 다시 확인').waitFor();
    unavailable=false;
    await button('팀 이름 다시 확인').click();
    await preview.waitFor();
    await settle();
    meetings=[{...meeting,startsAt:at('06:00')}];
    await start();
    assert.equal(await preview.count(),0);
    meetings=[];
    appointments=[];
    await start();
    await page.getByRole('button',{name:/남은 개인 할 일/}).click();
    await focus(tasks[0].id);
    empty=true;
    await start();
    await shot('empty');
    assert.equal(await preview.count(),0);
    assert.equal(await page.getByRole('button',{name:'할 일 추가',exact:true}).count(),1);
    console.log('PASS',width,'meeting, preparation, save, filter undo, retry, conflict, dates, team recovery, empty');
    await page.close();
  }
  assert.deepEqual(errors,[]);
} finally {
  await browser.close();
}
