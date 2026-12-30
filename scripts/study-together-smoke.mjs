// From the checkout after a frontend build:
// node scripts/study-together-smoke.mjs <playwright-core/index.mjs> <output> [--webkit] [--width 390]
// Pass --goals in a second output directory for account planning, sync and AI estimation.
// Pass --sync for independent desktop and phone contexts with the same mock account.
import assert from 'node:assert/strict';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const apple = process.argv.includes('--webkit');
const engine = apple ? 'webkit' : 'chrome';
const out = resolve(process.argv[3], engine);
const dist = resolve('frontend/dist');
const base = 'https://qa.invalid';
const date = '2026-12-28';
const id = i => '11111111-1111-4111-8110-' + String(i).padStart(12, '0');
const account = { id:id(1), displayName:'지우', today:date, timeZone:'Asia/Seoul' };
const seconds = minutes => minutes.map(n => n == null ? null : 60*n);
const contacts = [['민서','저녁 스터디'], ['준호',null], ['하늘','독서 모임'], ['유진',null], ['지호',null]];

// The clock advances explicitly, independently of how long a test takes to render.
async function fixture(page, sync = { version:0, daily:180, minutes:{}, writes:[], keys:new Map() }) {
  const now = Date.parse(date + 'T20:30:00+09:00');
  const state = {
    at:now, unavailable:false, dropStop:false, session:null, elapsed:0, added:0,
    sharing:{ mode:'PRIVATE', friendIds:[] },
    people:contacts.map(([displayName,note],i) => ({
      id:id(i+2), displayName, note, status:'FRIEND', unreadMessages:i===0?3:0, unreadThrough:i===0?id(103):null,
    })),
    profiles:[
      {mode:'BOTH',status:'FOCUS',elapsedSeconds:1920,week:seconds([100,165,0,75,210,120,135])},
      {mode:'STATUS',status:'FOCUS',elapsedSeconds:null,week:null},
      {mode:'BOTH',status:'BREAK',elapsedSeconds:null,week:seconds([65,0,40,55,30,155,100])},
      {mode:'TIME',status:null,elapsedSeconds:null,week:seconds([null,null,null,0,135,165,0])},
      {mode:'PRIVATE',status:null,elapsedSeconds:null,week:null},
    ],
    chatReads:[], receipts:[], cheers:[], timers:[], grants:[], grantKeys:[], errors:[], sync, studyReads:0,
  };
  const advance = async value => {
    // Let React apply the write response and the parent snapshot in the same
    // time slice before simulating the next elapsed interval.
    if(value)await page.evaluate(()=>new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(done))));
    if (state.session && !state.session.paused) {
      state.elapsed+=Math.min(value,state.session.remainingSeconds);
      state.session.remainingSeconds-=value;
      if(state.session.remainingSeconds<=0){
        state.added+=state.elapsed;
        state.session=null;
        state.elapsed=0;
      }
    }
    state.at+=value*1000;
    await page.clock.setFixedTime(new Date(state.at));
  };
  const me = () => ({
    now:new Date(state.at).toISOString(), date:state.day ?? date, session:state.session,
    goal:{version:sync.version,daily:sync.daily,minutes:sync.date===(state.day??date)?sync.minutes:{}},
    week:[...seconds([60,115,30,0,95,0]),4800+state.added+state.elapsed],
    taskSeconds:{[id(201)]:35*60+state.added+state.elapsed,[id(202)]:25*60},
    focusSeconds: 380*60+state.added+state.elapsed,
  });
  const board = () => ({
    ...me(),sharing:state.sharing,
    friends:state.people.map(({id,displayName,note},i)=>({id,displayName,note,...state.profiles[i],
      overlapWeek:i===0 && state.sharing.mode==='BOTH' && state.sharing.friendIds.includes(id) ? seconds([35,20,0,0,40,0,15]) : null })),
  });
  const processed = new Map();
  const timer = (body,key) => {
    state.timers.push({key,body});
    assert.ok(key);
    assert.deepEqual(Object.keys(body).sort(),['action',body.action==='START'?'minutes':'sessionId',...(body.taskId ? ['taskId'] : [])]);
    if(processed.has(key)) {
      assert.deepEqual(body,processed.get(key));
      return;
    }
    processed.set(key,body);
    if(body.action==='START'){
      assert.equal(state.session,null,'second active timer');
      state.session={id:id(60+processed.size),minutes:body.minutes,taskId:body.taskId??null,remainingSeconds:body.minutes*60,paused:false};
    } else {
      assert.equal(body.sessionId,state.session.id);
      if(body.action==='STOP'){
        state.added+=state.elapsed;
        state.elapsed=0;
        state.session=null;
      }else{
        assert.ok(['PAUSE','RESUME'].includes(body.action));
        state.session.paused=body.action==='PAUSE';
      }
    }
  };

  await advance(0);
  await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:base}]);
  await page.routeWebSocket('**/*',socket=>socket.close());
  page.on('pageerror',error=>state.errors.push(error.message));
  await page.route('**/*',async route=>{
    const req=route.request(), url=new URL(req.url()), path=url.pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    try{
      if(url.origin!==base)return route.abort();
      if(req.isNavigationRequest() || path.startsWith('/assets/') || path.startsWith('/icons/')){
        const file=resolve(dist,req.isNavigationRequest()?'index.html':path.slice(1));
        assert.ok(file.startsWith(dist+sep));
        return route.fulfill({path:file});
      }
      if(path==='/api/me')return send(account);
      if(path==='/api/csrf')return send({token:'qa',headerName:'X-CSRF-TOKEN',viewer:account.id});
      if(path==='/api/inbox/unread-count')return send({viewer:account.id,notices:0,interactions:2});
      if(path==='/api/friends'||path==='/api/friends/entry'){
        const pending={id:id(77),displayName:'수락 전',status:'RECEIVED',note:null};
        return send({account,viewer:account.id,items:[...state.people,pending]});
      }
      if(path==='/api/today'){
        if(state.noToday)return send({},503);
        const tasks=(state.titles ?? ['알고리즘 오답 정리','팀 발표 자료 준비']).map((title,i)=>({
          id:id(201+i),title,plannedDate:date,capturedDate:null,dueAt:null,
          completedAt:i===state.done?date+'T05:20:00Z':null,memo:null,version:0,source:null
        }));
        return send({date:state.day??date,meetings:[],events:[],tasks,unplannedTasks:[],progress:{total:tasks.length,done:tasks.filter(t=>t.completedAt).length}});
      }
      if(path==='/api/today/panels')return send({},404);
      if(path.endsWith('/routine'))return send({date,templateId:null,entries:[],templates:[]});
      if(path.endsWith('/candidates'))return send({reflection:null,candidates:[]});
      if(path.includes('/weeks/'))return send({days:[]});
      if(path.startsWith('/api/ai/'))return send([]);
      if(path.startsWith('/api/friends/') && path.endsWith('/chat')){
        assert.equal(req.method(),'GET','study entry must never send a chat draft');
        state.chatReads.push(path);
        const items=[103,102,101].map(n=>({
          id:id(n),sequence:n,mine:false,name:'민서',body:'질문 '+n,createdAt:date+'T09:00:00Z',
        }));
        return send({viewer:account.id,items,nextCursor:null});
      }
      if(path.startsWith('/api/interactions/read-chat/')){
        state.receipts.push(path.split('/').at(-1));
        state.people[0].unreadMessages=0;
        state.people[0].unreadThrough=null;
        return route.fulfill({status:204,headers:{'X-Inbox-Viewer':account.id,'X-Inbox-Count':'1'}});
      }
      if(path.startsWith('/api/study/'))assert.equal(req.headers()['x-expected-account'],account.id);
      if(path==='/api/study/me'){state.studyReads++;return send(me());}
      if(path==='/api/study/friends'){
        if(state.gate)await state.gate;
        return state.unavailable?send({},503):send(board());
      }
      if(path==='/api/study/sharing'||path==='/api/study/timer'||path==='/api/study/goal'||path.endsWith('/cheers')){
        assert.equal(req.headers()['x-expected-account'],account.id);
        assert.equal(req.headers()['x-csrf-token'],'qa');
        const body=req.postDataJSON();
        const key=req.headers()['idempotency-key'];
        if(path==='/api/study/goal'){
          assert.equal(req.method(),'PUT');
          assert.ok(key);
          assert.deepEqual(Object.keys(body).sort(),['daily','date','expectedVersion','minutes']);
          assert.ok(Number.isInteger(body.daily) && body.daily > 0 && body.daily <= 1440);
          assert.ok(Object.values(body.minutes).every(n=>Number.isInteger(n)&&n>0));
          assert.ok(Object.values(body.minutes).reduce((a,b)=>a+b,0)<=1440);
          sync.writes.push({key,body});
          if(sync.keys.has(key))assert.deepEqual(sync.keys.get(key),body);
          else{
            if(state.rejectGoal || sync.version!==body.expectedVersion || body.date!==(state.day??date))
              return send({code:'VERSION_CONFLICT'},409);
            sync.keys.set(key,body);
            Object.assign(sync,{version:sync.version+1,daily:body.daily,minutes:body.minutes,date:body.date});
          }
          if(state.dropGoal){state.dropGoal=false;return send({code:'SERVER_ERROR'},503)}
          return send(me());
        }
        if(path==='/api/study/sharing'){
          assert.equal(req.method(),'PUT');
          assert.ok(key);
          const {mode,friendIds,expected}=body;
          if(!state.grantKeys.includes(key))assert.deepEqual(expected,state.sharing);
          if(state.conflict){
            state.sharing=state.conflict;
            state.conflict=null;
            return send({code:'CONFLICT'},409);
          }
          state.grants.push({mode,friendIds});
          state.grantKeys.push(key);
          state.sharing={mode,friendIds};
          if(state.dropGrant){state.dropGrant=false;return send({code:'SERVER_ERROR'},503)}
          return send(board());
        }
        assert.equal(req.method(),'POST');
        if(path.endsWith('/cheers')){
          assert.ok(key);
          state.cheers.push({path,body});
          return route.fulfill({status:204});
        }
        timer(body,key);
        if(state.dropStop && body.action==='STOP'){
          state.dropStop=false;
          return send({code:'SERVER_ERROR'},503);
        }
        return send(me());
      }
      return send({items:[]});
    }catch(error){
      state.errors.push(path+' '+error.message);
      return send({},500);
    }
  });
  return {state,advance};
}

async function exercise(browser,width) {
  const mobile=width<768;
  const page=await browser.newPage({
    viewport:{width,height:width===320?640:844},deviceScaleFactor:width===390?2:1,
    hasTouch:mobile,isMobile:mobile,timezoneId:'Asia/Seoul',locale:'ko-KR',serviceWorkers:'block',
  });
  page.setDefaultTimeout(6500);
  const {state,advance}=await fixture(page);
  const result={width,checks:[],captures:[],targets:[]};
  const byName=(name,root=page)=>root.getByRole('button',{name,exact:typeof name==='string'});
  const act=async locator=>mobile ? locator.tap() : locator.click();
  const press=async (name,root)=>act(byName(name,root));
  const toggle=name=>byName(new RegExp('^'+name+' 공유 대상'));
  const person=name=>byName(new RegExp('^'+name+' 공부 개요'));
  const profile=page.locator('.study-profile');
  const sharing=()=>press(/^내 공유 설정/);
  const dialog=page.locator('dialog[open]');
  const focus=page.locator('.study-focus');
  const today=page.locator('.planner-focus');
  const badge=page.locator('.friend-contact').first().locator('.new-messages');
  const back=async()=>{
    if(await byName('친구 목록').isVisible())await press('친구 목록');
    await person('민서').waitFor();
  };
  const study=async()=>{
    await press('같이 공부');
    await page.waitForURL(base+'/friends/study');
    await person('민서').waitFor();
  };
  const capture=async tag=>{
    await page.evaluate(()=>document.fonts.ready);
    const overflow=await page.evaluate(()=>{
      const errors=[];
      if(document.documentElement.scrollWidth>innerWidth+1)errors.push('screen');
      for(const e of document.querySelectorAll('.study-person,.study-profile,.study-focus,dialog[open],.planner-focus')){
        const r=e.getBoundingClientRect();
        if(r.height && (r.left < -1 || r.right>innerWidth+1 || e.scrollWidth>e.clientWidth+1))errors.push(e.className);
      }
      return errors;
    });
    assert.deepEqual(overflow,[],tag+' overflow '+overflow.join(', '));
    await page.mouse.move(0,0);
    const filename=tag+'-'+width+'.png';
    await page.screenshot({path:resolve(out,filename),animations:'disabled'});
    result.captures.push(filename);
  };
  const target=async (name,locator)=>{
    await locator.waitFor();
    const r=await locator.boundingBox();
    result.targets.push({name,w:Math.round(r.width),h:Math.round(r.height)});
    if(mobile)assert.ok(r.width>=43.9 && r.height>=43.9,name+' too small '+JSON.stringify(r));
  };
  const expectTimer=async (root,value)=>{
    await root.getByRole('timer').filter({hasText:value}).waitFor();
  };
  const assertUnseen=()=>{
    assert.deepEqual(state.chatReads,[]);
    assert.deepEqual(state.receipts,[]);
  };
  try{
    if(process.argv.includes('--goals')){
      const key='shareroom:focus-goal:'+account.id;
      const read=()=>page.evaluate(key=>localStorage.getItem(key),key);
      const input=name=>dialog.getByRole('textbox',{name,exact:true});
      const commit=byName('목표 적용',dialog);
      await page.addInitScript(({account,other})=>{
        localStorage.setItem('shareroom:goal-hours:'+account,'5');
        localStorage.setItem('shareroom:focus-goal:'+other,JSON.stringify({daily:11}));
      },{account:account.id,other:id(8)});
      const requests=[];
      page.on('request',r=>{if(new URL(r.url()).pathname.startsWith('/api/ai/') || r.method()==='POST')requests.push(r.method()+' '+new URL(r.url()).pathname)});
      await page.goto(base+'/today');
      await press('집중 설정',today);
      const open=()=>act(today.locator('.book-goal'));
      await byName(/목표 5시간/,today).waitFor();
      await open();
      for(const [hr,min,ok] of [['24','1',false],['24','0',true],['0','0',false],['0','1',true],['1','60',false],['0','1.',false],['1','100',false],['100','0',false],['2','40',true]]){
        await input('목표 시간').fill(hr);
        await input('목표 분').fill(min);
        assert.equal(await commit.isEnabled(),ok);
      }
      await target('목표 시간',input('목표 시간'));
      await target('할 일별 배분',byName('할 일별 배분',dialog));
      await target('목표 적용',commit);
      await capture('daily');
      await press('취소',dialog);
      assert.deepEqual(JSON.parse(await read()),{daily:300,synced:true});
      assert.equal(state.sync.version,1);
      await open();
      await input('목표 시간').fill('2');
      await input('목표 분').fill('40');
      await act(commit);
      await byName(/목표까지 1시간 20분/,today).waitFor();
      assert.equal(state.sync.daily,160);
      await page.reload();
      await press('집중 설정',today);
      await byName(/목표 2시간 40분/,today).waitFor();
      result.checks.push('legacy 5h retained, 1…1440 min, cancel, apply, refresh, account isolation');
      await open();
      await press('할 일별 배분',dialog);
      const ai=byName('AI로 빈칸 채우기',dialog);
      await target('AI 배분',ai);
      await capture('allocate');
      assert.ok(await commit.isDisabled());
      const first=input('알고리즘 오답 정리 예상 분'),second=input('팀 발표 자료 준비 예상 분');
      await target('시간 직접 입력',first);
      const before=requests.length;
      await act(ai);
      assert.ok(Number(await first.inputValue())>=35);
      assert.ok(Number(await second.inputValue())>=25);
      assert.ok(await commit.isEnabled());
      await capture('suggest');
      await first.fill('41');
      await second.fill('');
      await act(ai);
      assert.equal(await first.inputValue(),'41','keep manual edit');
      assert.equal(requests.length,before,'no remote AI or writes');
      await second.fill('10000');
      assert.ok(await commit.isDisabled());
      await second.fill('1440');
      assert.ok(await commit.isDisabled());
      await second.fill('70');
      await press('알고리즘 오답 정리 목표에 포함',dialog);
      await dialog.locator('.goal-total strong').getByText('1시간 10분').waitFor();
      await press('알고리즘 오답 정리 목표에 포함',dialog);
      assert.equal(await first.inputValue(),'41');
      await dialog.locator('.goal-total strong').getByText('1시간 51분').waitFor();
      await capture('adjust');
      await act(commit);
      await byName(/목표까지 31분/,today).waitFor();
      assert.deepEqual(state.sync.writes.at(-1).body,{expectedVersion:2,daily:160,date,minutes:{[id(201)]:41,[id(202)]:70}});
      assert.deepEqual(JSON.parse(await read()),{daily:300,synced:true});
      await capture('applied');
      result.checks.push('on device suggestions, edit, re-estimate blanks, exclusion, reject >24h, store only ids, date and minutes');
      await page.goto(base+'/friends/study');
      await press(/오늘 목표 1시간 51분/,focus);
      await first.waitFor();
      assert.equal(await second.inputValue(),'70');
      await first.fill('99');
      await press('취소',dialog);
      await press('오늘 할 일 연결',focus);
      await dialog.getByText('예상 41분').waitFor();
      await press('취소',dialog);
      await capture('study-plan');
      result.checks.push('same allocation and task picker in Study, unsaved edits discarded');
      await press(/오늘 목표 1시간 51분/,focus);
      await first.fill('80');
      Object.assign(state.sync,{daily:30,minutes:{},version:state.sync.version+1});
      await page.evaluate(key=>{
        window.dispatchEvent(new StorageEvent('storage',{key}));
      },'shareroom:focus-change:'+account.id);
      await byName('다시 불러오기',dialog).waitFor();
      assert.equal(await first.inputValue(),'80');
      await press('다시 불러오기',dialog);
      assert.equal(await input('목표 분').inputValue(),'30');
      await press('취소',dialog);
      await byName(/오늘 목표 30분/,focus).waitFor();
      result.checks.push('cross-tab conflict rejected and newest settings loaded');
      state.titles=['A'.repeat(95),'확률 복습','면접 연습 45분',...Array.from({length:16},(_,n)=>'과제 '+n)];
      state.done=1;
      await page.goto(base+'/today');
      await press('집중 설정',today);
      await open();
      await press('할 일별 배분',dialog);
      await act(ai);
      assert.equal(await input('확률 복습 예상 분').count(),0,'completed task excluded');
      assert.equal(await input('면접 연습 45분 예상 분').inputValue(),'45');
      await capture('long-plan');
      await input('과제 15 예상 분').fill('20');
      await act(commit);
      await dialog.waitFor({state:'hidden'});
      state.day='2026-12-29';
      await page.goto(base+'/friends/study');
      await byName(/오늘 목표 30분/,focus).waitFor();
      result.checks.push('long task list, completed excluded, Seoul day restores personal daily goal');
      state.day=date;
      state.noToday=true;
      await page.reload();
      await act(focus.locator('.study-goal'));
      await dialog.getByText('오늘의 할 일을 불러오지 못했어요.').waitFor();
      assert.ok(await commit.isDisabled());
      state.noToday=false;
      await press('다시 시도',dialog);
      await input('과제 15 예상 분').waitFor();
      await press('취소',dialog);
      result.checks.push('failed task read cannot reset a goal, retry recovers input');
      state.titles=[];
      await act(focus.locator('.study-goal'));
      await dialog.getByText(/오늘 목록에 할 일을 추가하면/).waitFor();
      assert.ok(await commit.isDisabled());
      await press('직접 설정',dialog);
      const persisted=await read();
      await page.evaluate(key=>{
        const original=Storage.prototype.setItem;
        Storage.prototype.setItem=function(name,value) {
          if (name===key||name.startsWith('shareroom:focus-change:'))throw new DOMException('No space','QuotaExceededError');
          return original.call(this,name,value);
        };
      },key);
      await input('목표 분').fill('45');
      await act(commit);
      await byName(/오늘 목표 45분/,focus).waitFor();
      assert.equal(state.sync.daily,45);
      assert.equal(await read(),persisted);
      result.checks.push('empty list, manual input preserved on server despite browser storage error');
      assert.deepEqual(state.errors,[]);
      return {...result,status:'pass'};
    }
    await page.goto(base+'/friends');
    await badge.getByText('3',{exact:true}).waitFor();
    await target('같이 공부',byName('같이 공부'));
    await capture('entry');
    await study();
    await target('친구별 개요',person('민서'));
    assert.equal(await page.locator('.study-person').count(),5);
    assert.match(await person('민서').innerText(),/2시간\s*15분/);
    assert.match(await person('유진').innerText(),/0분/);
    assert.doesNotMatch(await person('지호').innerText(),/0분/);
    assert.doesNotMatch(await page.locator('main').innerText(),/수락 전/);
    await capture('study');
    result.checks.push('chat entry, five study contacts, zero vs private');

    await target('오늘 할 일 연결',byName('오늘 할 일 연결',focus));
    assertUnseen();
    assert.equal(await profile.locator('.book-stack').count(),0);
    state.sharing={mode:'BOTH',friendIds:[id(2)]};
    await press('새로고침');
    await person('민서').getByText('함께 15분').waitFor();
    await act(person('민서'));
    await profile.getByText('동시에 집중한 시간').waitFor();
    assert.match(await profile.locator('.study-shared-total').innerText(), /1시간\s*50분/);
    assert.match(await profile.locator('.study-legend').innerText(), /함께\s*15분/);
    assert.match(await profile.innerText(), /동시에 집중한 날 4일/);
    result.checks.push('mutual interval shelf, 110 minutes instead of same-day totals');
    await profile.getByText('민서',{exact:true}).first().waitFor();
    assert.match(await profile.innerText(),/13시간\s*25분/);
    assert.match(await profile.innerText(),/32분/);
    assert.match(await profile.innerText(),/4일/);
    await capture('profile');
    await act(profile.locator('.study-day').nth(3));
    assert.match(await profile.locator('.study-legend').innerText(), /친구의 기록만/);
    await act(profile.locator('.study-day').nth(6));
    if(mobile){
      const start=byName('나도 25분 시작',profile);
      await target('나도 25분 시작',start);
      const measure=()=>start.evaluate(button=>{
        const r=button.getBoundingClientRect();
        const nav=document.querySelector('.workspace-nav').getBoundingClientRect();
        const hit=document.elementFromPoint(r.left+r.width/2,r.bottom-1);
        return {y:Math.round(r.top),bottom:Math.round(r.bottom),nav:Math.round(nav.top),reachable:button.contains(hit)};
      });
      result.startAtOpen=await measure();
      assert.ok(result.startAtOpen.reachable,'mobile start must be reachable before scrolling');
      await start.scrollIntoViewIfNeeded();
      result.startAfterScroll=await measure();
      assert.ok(result.startAfterScroll.reachable,'mobile start button obscured after scrolling '+JSON.stringify(result.startAfterScroll));
      if(!result.startAtOpen.reachable)await capture('profile-scrolled');
    }
    const compare=profile.getByRole('switch',{name:'나와 비교'});
    await target('나와 비교',compare);
    assert.equal(await compare.getAttribute('aria-checked'),'false');
    if(mobile)await act(compare);
    else await compare.press('Space');
    assert.equal(await compare.getAttribute('aria-checked'),'true');
    assert.match(await profile.innerText(),/1시간\s*20분/);
    const saturday=profile.locator('.study-day').nth(4);
    if(mobile)await act(saturday);
    else await saturday.press('Enter');
    assert.match(await profile.locator('.study-legend').innerText(),/12\.26.*민서\s*3시간\s*30분.*나\s*1시간\s*35분/s);
    assert.equal(await profile.locator('.study-day[aria-pressed=true]').count(),1);
    await capture('compare');
    await target('응원',byName('응원하기',profile));
    await press('응원하기',profile);
    await dialog.getByText(/민서.*응원/).first().waitFor();
    await press('취소',dialog);
    assert.deepEqual(state.cheers,[]);
    await press('응원하기',profile);
    await press('달성을 축하해요',dialog);
    await capture('cheer');
    await press('응원 보내기',dialog);
    await dialog.waitFor({state:'hidden'});
    assert.deepEqual(state.cheers,[{path:'/api/friends/'+id(2)+'/cheers',body:{phrase:'CONGRATS'}}]);
    assertUnseen();
    result.checks.push('today and week totals, comparison, cheer cancel and send');
    for(const name of ['준호','하늘','유진','지호']){
      await back();
      await act(person(name));
      await profile.getByText(name,{exact:true}).first().waitFor();
      const text=await profile.innerText();
      assert.doesNotMatch(text,/13시간\s*25분|32분째/);
      if(name==='하늘')assert.match(text,/7시간\s*25분/);
      if(name==='유진'){
        assert.match(text,/5시간\s*공부한 날/);
        assert.match(text,/공유한 4일/);
        assert.equal(await profile.locator('.study-day[aria-label*="미공개"]').count(),3);
        assert.equal(await profile.locator('.study-day[aria-label$="유진 0분"]').count(),2);
      }
      if(name==='준호'||name==='지호')assert.equal(await profile.getByRole('switch').count(),0);
      if(name==='준호')await capture('status');
      if(name==='지호')await capture('private');
    }
    await back();
    result.checks.push('switch profiles without leaking previous totals');

    state.sharing={mode:'PRIVATE',friendIds:[]};
    await press('새로고침');
    await person('민서').getByText('함께 15분').waitFor({state:'hidden'});
    await target('내 공유 설정',byName(/^내 공유 설정/));
    await sharing();
    assert.equal(await byName('나만 보기',dialog).getAttribute('aria-pressed'),'true');
    await press('상태와 시간',dialog);
    await target('공유 대상',toggle('민서'));
    assert.equal(await dialog.getByRole('checkbox').count(),0);
    assert.ok(await byName('설정 적용',dialog).isDisabled());
    await act(toggle('민서'));
    await act(toggle('하늘'));
    assert.equal(await toggle('민서').getAttribute('aria-pressed'),'true');
    assert.equal(await toggle('준호').getAttribute('aria-pressed'),'false');
    const preview=dialog.locator('.study-preview strong');
    assert.equal(await preview.innerText(),'민서, 하늘 · 상태와 시간');
    await target('설정 적용',byName('설정 적용',dialog));
    await capture('sharing');
    await press('취소',dialog);
    assert.deepEqual(state.grants,[]);
    await sharing();
    await press('시간만',dialog);
    await act(toggle('민서'));
    await act(toggle('준호'));
    await act(toggle('준호'));
    state.dropGrant=true;
    await press('설정 적용',dialog);
    await byName('다시 시도',dialog).waitFor();
    assert.equal(await preview.innerText(),'민서 · 시간만');
    await press('다시 시도',dialog);
    await dialog.waitFor({state:'hidden'});
    assert.deepEqual(state.grants,[0,1].map(()=>({mode:'TIME',friendIds:[id(2)]})));
    assert.equal(state.grantKeys[0],state.grantKeys[1]);
    await sharing();
    assert.equal(await toggle('민서').getAttribute('aria-pressed'),'true');
    await press('나만 보기',dialog);
    await press('설정 적용',dialog);
    await dialog.waitFor({state:'hidden'});
    assert.deepEqual(state.grants[2],{mode:'PRIVATE',friendIds:[]});
    result.checks.push('avatar toggles, preview, cancellation, time-only sharing with retry, revocation');

    await sharing();
    await press('상태와 시간',dialog);
    await act(toggle('민서'));
    state.conflict={mode:'STATUS',friendIds:[id(3)]};
    await press('설정 적용',dialog);
    await dialog.waitFor({state:'hidden'});
    await byName(/^내 공유 설정.*1명.*상태만/).waitFor();
    await sharing();
    assert.equal(await toggle('민서').getAttribute('aria-pressed'),'false');
    assert.equal(await toggle('준호').getAttribute('aria-pressed'),'true');
    await press('나만 보기',dialog);
    state.dropGrant=true;
    await press('설정 적용',dialog);
    await byName('다시 시도',dialog).waitFor();
    await press('취소',dialog);
    await dialog.waitFor({state:'hidden'});
    await byName(/^내 공유 설정.*나만 보기/).waitFor();
    assert.equal(state.grants.length,4);
    result.checks.push('conflicting write reloads remote settings, dismissing a lost response refreshes applied state');

    state.unavailable=true;
    await press('새로고침');
    await byName('다시 시도').waitFor();
    assert.doesNotMatch(await page.locator('main').innerText(),/민서|13시간\s*25분/);
    await capture('retry');
    state.unavailable=false;
    await press('다시 시도');
    await person('민서').waitFor();
    assertUnseen();
    result.checks.push('failed refresh removes stale study data and retry restores it');

    await press('친구 채팅');
    await badge.getByText('3',{exact:true}).waitFor();
    assertUnseen();
    await act(page.locator('.friend-contact').first());
    await page.getByText('질문 103',{exact:true}).waitFor();
    await capture('chat');
    if(!mobile){
      const editor=page.getByRole('textbox',{name:'채팅 메시지'});
      const draft='내일 저녁에 같이 공부할래?';
      await editor.fill(draft);
      const [confirmation]=await Promise.all([
        page.waitForEvent('dialog').then(async prompt=>{
          await prompt.dismiss();
          return prompt;
        }),
        press('같이 공부'),
      ]);
      assert.equal(confirmation.type(),'confirm');
      assert.match(confirmation.message(),/보내지 않은.*같이 공부/);
      assert.equal(page.url(),base+'/friends');
      assert.equal(await editor.inputValue(),draft);
      assert.ok(await page.getByText('질문 103',{exact:true}).isVisible());
      await capture('draft-preserved');
      await editor.fill('');
      result.checks.push('desktop study confirmation dismissed, conversation and unsent draft preserved');
    }
    await press('채팅 닫기');
    await badge.waitFor({state:'detached'});
    assert.deepEqual(state.receipts,[id(103)]);
    assert.ok(state.chatReads.every(path=>path==='/api/friends/'+id(2)+'/chat'));
    result.checks.push('unread retained until chat viewed, one receipt for the displayed message');

    await act(page.locator('.workspace-nav a[href="/today"]'));
    const settings=byName('집중 설정',today);
    if (width===320) await act(settings);
    await target('오늘 할 일 연결',byName('오늘 할 일 연결',today));
    await press('오늘 할 일 연결',today);
    await press(/알고리즘 오답 정리/,dialog);
    if (width===320) await act(settings);
    await target('집중 설정',settings);
    assert.equal(await settings.getAttribute('aria-expanded'),'false');
    const reads=state.studyReads;
    await act(settings);
    await byName('시간 설정',today).waitFor();
    assert.equal(state.studyReads,reads,'expanding focus controls should reuse the snapshot');
    await press(/목표까지/,today);
    await press('2시간',dialog);
    await press('목표 적용',dialog);
    await byName(/목표까지 40분/,today).waitFor();
    await act(settings);
    await today.locator('progress').waitFor();
    assert.equal(await settings.getAttribute('aria-expanded'),'false');
    await press('집중 시작',today);
    await byName('일시정지',today).waitFor();
    assert.equal(state.session.minutes,25);
    assert.equal(state.session.taskId,id(201));
    await advance(420);
    await act(page.locator('.workspace-nav a[href="/friends"]'));
    await study();
    await expectTimer(focus,'18:00');
    await capture('timer');
    await press('일시정지',focus);
    await byName('계속하기',focus).waitFor();
    await advance(180);
    await page.waitForLoadState('networkidle');
    await page.reload();
    await expectTimer(focus,'18:00');
    await press('계속하기',focus);
    await byName('일시정지',focus).waitFor();
    await advance(60);
    await act(page.locator('.workspace-nav a[href="/today"]'));
    await expectTimer(today,'17:00');
    await act(settings);
    assert.match(await today.locator('.book-stack').innerText(),/알고리즘 오답 정리\s*43분/);
    assert.equal(await today.locator('.focus-spine[aria-current="true"]').count(),1);
    await act(settings);
    await expectTimer(today,'17:00');
    await capture('today');
    await press('집중 중지',today);
    await press('취소',dialog);
    assert.equal(state.timers.length,3);
    await press('집중 중지',today);
    state.dropStop=true;
    await press('기록하고 종료',dialog);
    await byName('다시 시도',today).waitFor();
    await press('다시 시도',today);
    await byName('집중 시작',today).waitFor();
    assert.deepEqual(state.timers.map(t=>t.body.action),['START','PAUSE','RESUME','STOP','STOP']);
    assert.equal(state.timers[3].key,state.timers[4].key);
    assert.equal(state.added,480);
    result.checks.push('Today → study → pause and reload → resume → Today, lost response replay');

    // Synthetic page visibility. Hold every board response, including any second
    // read triggered by the account refresh, until the old snapshot is checked.
    await act(page.locator('.workspace-nav a[href="/friends"]'));
    await study();
    await page.evaluate(()=>{
      Object.defineProperty(document,'hidden',{value:true,configurable:true});
      Object.defineProperty(document,'visibilityState',{value:'hidden',configurable:true});
      document.dispatchEvent(new Event('visibilitychange'));
    });
    await page.locator('.study-person').first().waitFor({state:'detached'});
    const gate=Promise.withResolvers();
    state.gate=gate.promise;
    const refreshing=page.waitForRequest(req=>req.url()===base+'/api/study/friends');
    try{
      await page.evaluate(()=>{
        delete document.hidden;
        delete document.visibilityState;
        document.dispatchEvent(new Event('visibilitychange'));
      });
      await refreshing;
      await page.evaluate(()=>new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(done))));
      assert.equal(await page.locator('.study-person,.study-profile').count(),0,'stale names before revalidation');
    }finally{
      state.gate=null;
      gate.resolve();
    }
    await person('민서').waitFor();
    result.checks.push('synthetic visibility change with blocked revalidation does not expose stale records');

    if(width===320||width===390){
      // Long lists must scroll inside the picker without putting actions out of reach.
      for(let i=0;i<18;i++){
        state.people.push({id:id(200+i),displayName:'매일 아침 함께 공부를 시작하는 친구 '+(i+1),
          note:'개인 메모 '+(i+1),status:'FRIEND',unreadMessages:0,unreadThrough:null});
        state.profiles.push({mode:'PRIVATE',status:null,elapsedSeconds:null,week:null});
      }
      await press('새로고침');
      await person('매일 아침 함께 공부를 시작하는 친구 18').waitFor();
      await act(person('민서'));
      await press('나도 25분 시작',profile);
      await byName('일시정지',focus).waitFor();
      assert.equal(state.timers.length,6);
      await act(person('하늘'));
      await press('내 타이머 보기',profile);
      await expectTimer(focus,'25:00');
      assert.equal(state.timers.length,6);
      await press('종료',focus);
      await press('기록하고 종료',dialog);
      await byName('25분 시작',focus).waitFor();
      result.checks.push('start from mobile profile, return to running timer without duplicate start');
      await sharing();
      await press('상태만',dialog);
      await act(toggle('매일 아침 함께 공부를 시작하는 친구 18'));
      await capture('long-list');
      const search=dialog.getByRole('searchbox',{name:'친구 찾기'});
      await search.fill('개인 메모 18');
      assert.equal(await dialog.locator('.study-choices button').count(),1);
      assert.equal(await toggle('매일 아침 함께 공부를 시작하는 친구 18').getAttribute('aria-pressed'),'true');
      await search.fill('검색 결과 없음');
      await dialog.getByText('일치하는 친구가 없어요.').waitFor();
      assert.match(await preview.innerText(),/친구 18/);
      await search.fill('');
      await press('설정 적용',dialog);
      await dialog.waitFor({state:'hidden'});
      assert.deepEqual(state.grants.at(-1),{mode:'STATUS',friendIds:[id(217)]});
      result.checks.push('23 contacts with long names, select last recipient by ID');

      state.people=[];
      state.sharing={mode:'PRIVATE',friendIds:[]};
      await press('새로고침');
      await page.locator('.study-person').first().waitFor({state:'detached'});
      await focus.waitFor();
      await capture('alone');
      await press('집중 시간 설정',focus);
      for(const value of ['0','181','1.5','','1']){
        await dialog.locator('#focus-minutes').fill(value);
        assert.equal(await byName('적용',dialog).isEnabled(),value==='1');
      }
      await press('1분 늘리기',dialog);
      assert.equal(await dialog.locator('#focus-minutes').inputValue(),'2');
      await press('1분 줄이기',dialog);
      assert.ok(await byName('1분 줄이기',dialog).isDisabled());
      await press('적용',dialog);
      await press('1분 시작',focus);
      await byName('일시정지',focus).waitFor();
      await advance(61);
      await byName('1분 시작',focus).waitFor();
      await act(page.locator('.workspace-nav a[href="/today"]'));
      await press('집중 설정',today);
      await expectTimer(today,'01:00');
      assert.equal(state.added,540);
      result.checks.push('solo focus, custom time validation, auto finish and Today preference');
    }
    assert.deepEqual(state.errors,[]);
    return {...result,status:'pass'};
  }catch(error){
    await page.screenshot({path:resolve(out,'failure-'+width+'.png')}).catch(()=>{});
    console.error(engine,width,error.message,state.errors,result.startAtOpen,result.startAfterScroll);
    return {...result,status:'fail',reason:error.message,errors:state.errors};
  }finally{await page.close()}
}

// Real isolated browser storage areas sharing only the authenticated fake API.
async function accountSync(browser,width) {
  const pc=await browser.newPage({viewport:{width:1366,height:850},serviceWorkers:'block',locale:'ko-KR'});
  const phone=await browser.newPage({viewport:{width,height:width===320?640:844},isMobile:true,hasTouch:true,
    timezoneId:'America/New_York',serviceWorkers:'block',locale:'ko-KR'});
  pc.setDefaultTimeout(6500);
  phone.setDefaultTimeout(6500);
  const {state:left}=await fixture(pc);
  const {sync}=left;
  const {state:right}=await fixture(phone,sync);
  const key='shareroom:focus-goal:'+account.id;
  const dialog=p=>p.locator('dialog[open]');
  const textbox=(p,name)=>dialog(p).getByRole('textbox',{name,exact:true});
  const press=async (p,name)=>{
    const button=p.getByRole('button',{name,exact:typeof name==='string'});
    if(p===phone)await button.tap();
    else await button.click();
  };
  const apply=async p=>{
    await press(p,'목표 적용');
    await dialog(p).waitFor({state:'hidden'});
  };
  const input=async (p,h,m)=>{
    await press(p,'직접 설정');
    await textbox(p,'목표 시간').fill(String(h));
    await textbox(p,'목표 분').fill(String(m));
  };
  const checkGoal=async (p,text)=>p.locator('.book-goal,.study-goal').filter({hasText:text}).waitFor();
  const focus=async p=>p.evaluate(()=>window.dispatchEvent(new Event('focus')));
  const result={width,checks:[],captures:[]};
  const shot=async (p,name)=>{
    assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1
      && [...document.querySelectorAll('dialog[open],.goal-body,.goal-review,.goal-recovery')].every(e=>e.scrollWidth<=e.clientWidth+1)));
    const file=name+'-'+width+'.png';
    await p.screenshot({path:resolve(out,file),animations:'disabled'});
    result.captures.push(file);
  };
  try{
    await phone.goto(base+'/today');
    await press(phone,'집중 설정');
    await checkGoal(phone,'목표 3시간');
    assert.equal(sync.writes.length,0,'empty devices must not initialize account settings');
    const saved={daily:165,plan:{date,minutes:{[id(201)]:40,[id(202)]:80}}};
    await pc.addInitScript(({key,saved})=>{
      if(!localStorage.getItem(key))localStorage.setItem(key,JSON.stringify(saved));
    },{key,saved});
    await pc.goto(base+'/today');
    await press(pc,'집중 설정');
    await checkGoal(pc,'목표 2시간');
    await pc.waitForFunction(key=>JSON.parse(localStorage.getItem(key))?.synced,key);
    assert.deepEqual(sync.writes.map(w=>w.body),[{date,daily:165,minutes:saved.plan.minutes,expectedVersion:0}]);
    await focus(phone);
    await checkGoal(phone,'목표 2시간');
    assert.equal(await phone.evaluate(key=>localStorage.getItem(key),key),null);
    await phone.goto(base+'/friends/study');
    await press(phone,/오늘 목표 2시간/);
    const title='알고리즘 오답 정리 예상 분';
    await textbox(phone,title).waitFor();
    assert.equal(await textbox(phone,title).inputValue(),'40');
    assert.equal(await textbox(phone,'팀 발표 자료 준비 예상 분').inputValue(),'80');
    await shot(phone,'synced-allocation');
    result.checks.push('no write from fresh phone, one first-device import for both daily and allocations, independent browser storage and timezone');
    await textbox(phone,title).fill('51');
    await apply(phone);
    await focus(pc);
    await checkGoal(pc,'목표 2시간 11분');
    await press(pc,/목표 2시간 11분/);
    assert.equal(await textbox(pc,title).inputValue(),'51');
    assert.equal(sync.writes.length,2);
    await input(pc,2,46);
    await press(phone,/오늘 목표 2시간 11분/);
    await input(phone,3,15);
    await apply(pc);
    await press(phone,'목표 적용');
    await phone.getByRole('button',{name:'내 입력 유지'}).waitFor();
    assert.equal(await textbox(phone,'목표 분').inputValue(),'15');
    assert.equal(sync.daily,166);
    await shot(phone,'concurrent-edit');
    await press(phone,'내 입력 유지');
    assert.equal(sync.daily,166,'must wait for explicit confirmation');
    await apply(phone);
    assert.equal(sync.daily,195);
    assert.deepEqual(sync.writes.slice(-3).map(w=>w.body.expectedVersion),[2,2,3]);
    result.checks.push('phone to desktop refresh, stale version 409 preserves edits, explicit reapply');
    await focus(pc);
    await checkGoal(pc,'목표 3시간 15분');
    await press(pc,/목표 3시간 15분/);
    await input(pc,4,10);
    left.dropGoal=true;
    await press(pc,'목표 적용');
    await dialog(pc).getByText(/저장 결과를 확인하지 못했어요/).waitFor();
    assert.equal(await textbox(pc,'목표 분').inputValue(),'10');
    await apply(pc);
    assert.equal(sync.version,5);
    assert.equal(sync.writes.at(-2).key,sync.writes.at(-1).key);
    result.checks.push('lost write response, retry same key and one revision');
    const prior={daily:101,plan:{date,minutes:{[id(201)]:55}}};
    await phone.evaluate(({key,prior})=>localStorage.setItem(key,JSON.stringify(prior)),{key,prior});
    await phone.reload();
    await checkGoal(phone,'오늘 목표 4시간 10분');
    await press(phone,'목표 확인');
    await shot(phone,'review');
    await press(phone,'기기 설정 보기');
    await textbox(phone,title).waitFor();
    assert.equal(await textbox(phone,title).inputValue(),'55');
    await shot(phone,'preview');
    await press(phone,'취소');
    assert.equal(sync.version,5);
    assert.deepEqual(await phone.evaluate(key=>JSON.parse(localStorage.getItem(key)),key),prior);
    await press(phone,'목표 확인');
    await press(phone,'기기 설정 보기');
    await apply(phone);
    assert.equal(sync.daily,101);
    assert.deepEqual(sync.minutes,prior.plan.minutes);
    await focus(pc);
    await checkGoal(pc,'목표 55분');
    await pc.reload();
    await press(pc,'집중 설정');
    await checkGoal(pc,'목표 55분');
    assert.equal(sync.version,6);
    result.checks.push('divergent device setting preview, cancel preserves both, confirmed recovery syncs default and minutes');
    await phone.evaluate(key=>localStorage.setItem(key,JSON.stringify({daily:142})),key);
    await phone.reload();
    await press(phone,'목표 확인');
    await press(phone,'계정 목표 유지');
    await press(phone,'취소');
    await phone.reload();
    await checkGoal(phone,'오늘 목표 55분');
    assert.equal(await phone.locator('.goal-recovery').count(),0);
    assert.equal(sync.version,6);
    left.day=right.day='2026-12-29';
    await Promise.all([pc.reload(),phone.reload()]);
    await press(pc,'집중 설정');
    await checkGoal(pc,'목표 1시간 41분');
    await checkGoal(phone,'오늘 목표 1시간 41분');
    assert.equal(sync.version,6);
    result.checks.push('account choice retained after reload, server Seoul midnight restores default on both devices');
    // Another clean account state. A task disappeared before initial upload.
    const unimported={daily:143,plan:{date:right.day,minutes:{[id(201)]:42,[id(999)]:19}}};
    await phone.evaluate(({key,unimported})=>localStorage.setItem(key,JSON.stringify(unimported)),{key,unimported});
    Object.assign(sync,{daily:180,version:0,date:right.day,minutes:{}});
    right.rejectGoal=true;
    await phone.reload();
    await press(phone,'목표 확인');
    assert.deepEqual(await phone.evaluate(key=>JSON.parse(localStorage.getItem(key)),key),unimported);
    assert.equal(sync.version,0);
    right.rejectGoal=false;
    await dialog(phone).getByText(/목록에서 빠진 할 일/).waitFor();
    assert.equal(await textbox(phone,title).inputValue(),'42');
    await apply(phone);
    assert.equal(sync.daily,143);
    assert.deepEqual(sync.minutes,{[id(201)]:42});
    result.checks.push('failed initial import preserved, missing task removed on explicit review and save');
    assert.deepEqual([...left.errors,...right.errors],[]);
    return {...result,status:'pass',reads:[left.studyReads,right.studyReads],writes:sync.writes.length,accepted:sync.keys.size};
  }catch(error){
    console.error(engine,width,error.message,left.errors,right.errors);
    await Promise.all([phone,pc].map((p,i)=>p.screenshot({path:resolve(out,'failure-'+width+'-'+i+'.png')}).catch(()=>{})));
    return {...result,status:'fail',reason:error.message,errors:[...left.errors,...right.errors]};
  }finally{
    await Promise.all([phone.close(),pc.close()]);
  }
}

mkdirSync(out,{recursive:true});
const widths=process.argv.includes('--width')?[Number(process.argv[process.argv.indexOf('--width')+1])]
  :apple||process.argv.includes('--sync')?[320,390]:[390,320,768,1366];
const bundle=readFileSync(resolve(dist,'index.html'),'utf8').match(/\/assets\/(index-[^"]+\.js)/)?.[1];
const browser=apple?await webkit.launch():await chromium.launch({channel:'chrome'});
try{
  const tests=[];
  for(const width of widths){
    const result=process.argv.includes('--sync')?await accountSync(browser,width):await exercise(browser,width);
    tests.push(result);
    console.log(engine,width,result.status,result.checks.length);
    if(result.status!=='pass')process.exitCode=1;
  }
  const file=widths.length===1?'results-'+widths[0]+'.json':'results.json';
  writeFileSync(resolve(out,file),JSON.stringify({engine,version:browser.version(),bundle,synthetic:true,tests},null,2));
}finally{await browser.close()}
