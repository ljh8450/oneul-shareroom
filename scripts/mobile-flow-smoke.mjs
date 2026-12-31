import assert from 'node:assert/strict';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
const {chromium}=await import(pathToFileURL(resolve(process.argv[2])));
const browser=await chromium.launch({channel:'chrome'});
const id='11111111-1111-4111-8111-111111111111', mid='22222222-2222-4222-8222-222222222222';
const team='/teams/'+id, meeting=team+'/meetings/'+mid;
const date='2026-12-14';
const task={id:mid,title:'발표 준비하기',plannedDate:date,version:1};
const group={id,name:'월요 독서 모임',role:'LEADER'};
const record={id:mid,teamId:id,title:'12월의 책 함께 읽기',status:'SCHEDULED',startsAt:date+'T01:00:00Z',version:1};
const data={
 '/api/teams':{items:[group]},
 ['/api'+team]:{team:group,members:[{membershipId:id,displayName:'지민',accountId:id,role:'LEADER'}]},
 ['/api'+team+'/meetings']:{current:record,recent:[]},
 ['/api'+team+'/materials']:{items:[]},
 ['/api'+meeting]:{meeting:record,materials:[],preparations:[],reminderEnabled:false},
 ['/api'+meeting+'/stage']:{status:'IDLE',slide:null},
 ['/api'+meeting+'/followup-agenda']:{items:[]},
 ['/api'+meeting+'/shared-tasks']:{items:[]},
 '/api/today/live-stages':{items:[]},'/api/planner/months/2026-12':[],
 '/api/today':{date,meetings:[record],events:[],tasks:[task],unplannedTasks:[],progress:{done:0,total:1}},
 '/api/notices':{items:[null,date].map((readAt,i)=>({id:String(i),teamId:id,title:'독서 모임 공지',body:'다음 모임에서 만나요.',createdAt:record.startsAt,readAt})),unreadCount:1,nextCursor:null}
};
try{
for(const width of [390,320,360,430]){
 const p=await browser.newPage({viewport:{width,height:width===320?640:844},hasTouch:true,serviceWorkers:'block'});
 await p.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
 p.setDefaultTimeout(3000);
 const errors=[];
 p.on('pageerror',e=>{errors.push(e.message);console.error(e.message)});
 let account=id,shifted=0;
 const timers=new Map();
 await p.route('**/*',r=>{
  const u=new URL(r.request().url()),path=u.pathname;
  if(u.host!=='qa.invalid')return r.abort();
  if(path==='/icons/wordmark.svg')return r.fulfill({path:resolve('frontend/dist/icons/wordmark.svg')});
  if(path==='/api/interactions')return r.fulfill({json:{viewer:account,items:[]}});
  if(path==='/api/inbox/unread-count')return r.fulfill({json:{viewer:account,notices:1,interactions:0}});
  if(r.request().isNavigationRequest()||path.startsWith('/assets/'))return r.fulfill({path:resolve('frontend/dist',path.startsWith('/assets/')?path.slice(1):'index.html')});
  if(path==='/api/me')return r.fulfill({json:{id:account,displayName:'지민',timeZone:'Asia/Seoul',today:date}});
  if(path==='/api/csrf')return r.fulfill({json:{token:'test',headerName:'X-CSRF-TOKEN',viewer:account}});
  if(path==='/api/study/me'||path==='/api/study/timer'){
   assert.equal(r.request().headers()['x-expected-account'],account);
   const now=Date.now()+shifted;
   if(path==='/api/study/timer'){
    const body=r.request().postDataJSON();
    assert.equal(r.request().headers()['x-csrf-token'],'test');
    assert.ok(r.request().headers()['idempotency-key']);
    if(body.action==='START')timers.set(account,{minutes:body.minutes,end:now+body.minutes*60000});
    else {assert.equal(body.action,'STOP');assert.equal(body.sessionId,mid);timers.delete(account);}
   }
   const timer=timers.get(account);
   const session=timer?.end>now?{id:mid,minutes:timer.minutes,remainingSeconds:Math.ceil((timer.end-now)/1000),paused:false}:null;
   return r.fulfill({json:{date,now:new Date(now).toISOString(),week:Array(7).fill(0),session}});
  }
  return r.fulfill({status:data[path]?200:404,json:data[path]||{}});
 });
 const go=path=>p.goto('https://qa.invalid'+path);
 const btn=name=>p.getByRole('button',{name,exact:true});
 async function snap(name){
  await p.screenshot({path:resolve(process.argv[3],name+width+'.png')});
  assert.equal(await p.evaluate(()=>document.documentElement.scrollWidth),width,name);
 }
 await go('/today');
 await btn('집중 설정').waitFor();
 await p.locator('.today-schedule li').waitFor();
 await snap('today');
 if(await btn('날짜 이동').isVisible()) await btn('날짜 이동').click();
 await btn('월간 캘린더').click();
 await p.locator('.calendar-day[aria-pressed=true]').click();
 await p.locator('.today-schedule').waitFor();
 await btn('집중 설정').click();
 await btn('시간 설정').click();
 await btn('45분').click();
 await snap('focus');
 await btn('취소').click();
 const timer=p.getByRole('timer');
 assert.equal(await timer.innerText(),'25:00');
 await btn('시간 설정').click();
 for(const v of ['','0','1.5','181','1','180','37']){
  await p.locator('#focus-minutes').fill(v);
  assert.equal(await btn('적용').isEnabled(),['1','180','37'].includes(v));
 }
 await btn('적용').click();
 assert.equal(await timer.innerText(),'37:00');
 await btn('집중 시작').click();
 await btn('집중 중지').waitFor();
 await p.reload();
 await btn('집중 중지').waitFor();
 assert.equal(await btn('시간 설정').count(),0);
 assert.match(await timer.innerText(),/^(37:00|36:\d\d)$/);
 await btn('집중 중지').click();
 await btn('기록하고 종료').click();
 await btn('집중 시작').waitFor();
 const switchTo=async viewer=>{
  account=viewer;
  await Promise.all([
   p.waitForResponse(res=>res.url().endsWith('/api/study/me') && res.request().headers()['x-expected-account']===viewer),
   p.reload(),
  ]);
 };
 await switchTo(mid);
 await btn('집중 설정').click();
 assert.equal(await timer.innerText(),'25:00');
 await switchTo(id);
 await btn('집중 설정').click();
 assert.equal(await timer.innerText(),'37:00');
 if(width===390){
  await p.evaluate(id=>localStorage.setItem('shareroom:focus-end:'+id,String(Date.now()+600000)),id);
  await p.reload();
  await p.getByText(/이전 타이머는 이 기기에서만/).waitFor();
  assert.match(await timer.innerText(),/^(10:00|09:\d\d)$/);
  await btn('집중 중지').click();
  await btn('타이머 종료').click();
  await btn('집중 설정').click();
  assert.equal(await timer.innerText(),'37:00');
  assert.equal(await p.evaluate(id=>localStorage.getItem('shareroom:focus-end:'+id),id),null);
  assert.equal(timers.size,0);
 }
 const tools = p.locator('.today-tools:not([open]) summary');
 if(await tools.isVisible()) await tools.click();
 await btn('할 일').click();
 await p.locator('.today-tasks').waitFor();
 await snap('tasks');
 const box=await p.locator('.today-task h3').first().boundingBox();
 assert.ok(box && box.y+box.height < (await p.locator('.workspace-nav').boundingBox()).y,'first task visible');
 await btn('내 준비').click();
 assert.equal(await p.locator('.today-schedule').isVisible(),false);
 await btn('회고').click();
 await p.locator('#reflection-heading').waitFor();
 await go('/today#task-'+mid);
 await p.locator('#task-'+mid).waitFor();
 await go('/notifications');
 await btn('앱 설치').click();
 await snap('install');
 await p.locator('#app-install-title').waitFor();
 await go('/inbox');
 await btn('안 읽음').click();
 assert.equal(await p.locator('.notice-row:visible').count(),1);
 await snap('inbox');
 await btn('읽음').click();
 assert.equal(await p.locator('.notice-row:visible').count(),1);
 const help=p.getByRole('link',{name:'고객센터 문의하기',exact:true});
 await p.locator('.notice-row:visible').evaluate(el=>{el.style.minHeight='150vh'});
 await p.evaluate(()=>window.scrollTo(0, innerHeight));
 await p.waitForFunction(()=>scrollY>100);
 assert.ok(Math.abs((await help.boundingBox()).y)<10);
 await help.click();
 await p.getByRole('heading',{name:'고객센터',exact:true}).waitFor();
 await go('/profile');
 await btn('내 데이터').click();
 await p.locator('#data-settings-heading').waitFor();
 await btn('프로필').click();
 await p.locator('#profile-display-name').fill('저장 전 표시 이름');
 await btn('도움말').click();
 await btn('프로필').click();
 assert.equal(await p.locator('#profile-display-name').inputValue(),'저장 전 표시 이름');
 await snap('profile');
 await p.getByRole('link',{name:'고객센터',exact:true}).click();
 await p.getByRole('heading',{name:'고객센터',exact:true}).waitFor();
 await btn('내 문의').click();
 await p.getByRole('region',{name:'내 문의'}).waitFor();
 await go(team);
 await btn('멤버').click();
 await p.locator('#team-members').waitFor();
 await snap('members');
 await btn('초대').click();
 await p.locator('#team-invites').waitFor();
 await snap('invite');
 await go(meeting+'#preparations');
 await p.locator('#preparations').waitFor();
 await snap('prepare');
 await btn('일정').click();
 await snap('meeting');
 await go(meeting+'#live-stage');
 await p.locator('#live-stage').waitFor();
 await p.locator('#meeting-presentation').waitFor();
 await p.getByRole('button',{name:'통화 채팅',exact:true}).click();
 await p.getByRole('region',{name:'회차 채팅'}).waitFor();
 await go(meeting+'#meeting-feedback');
 await p.locator('#meeting-feedback').waitFor();
 await go(team+'#team-notices');
 await p.locator('#team-notices').waitFor();
 await go(meeting+'/finalize');
 await p.locator('#meeting-summary').fill('안건 정리');
 await btn('마무리 저장').click();
 const title=p.getByLabel('다음 회차 제목');
 await title.waitFor();
 await title.fill('다음 모임');
 await snap('next');
 await btn('준비').click();
 await btn('준비 추가').click();
 await btn('요약').click();
 await btn('마무리 저장').click();
 await btn('준비 삭제').waitFor();
 await btn('준비 삭제').click();
 await btn('자료').click();
 await btn('요약').click();
 assert.equal(await p.locator('#meeting-summary').inputValue(),'안건 정리');
 await btn('다음 회차').click();
 assert.equal(await title.inputValue(),'다음 모임');
 await go('/today');
 await btn('집중 설정').click();
 await btn('시간 설정').click();
 await btn('60분').click();
 await btn('적용').click();
 await p.reload();
 await btn('집중 설정').click();
 assert.equal(await timer.innerText(),'60:00');
 await p.clock.install();
 await btn('시간 설정').click();
 await p.locator('#focus-minutes').fill('1');
 await btn('적용').click();
 await btn('집중 시작').click();
 await btn('집중 중지').waitFor();
 shifted+=61000;
 await p.clock.fastForward(61000);
 await p.getByText('집중 시간이 끝났어요.').waitFor();
 await btn('집중 시작').click();
 await btn('집중 중지').click();
 await btn('기록하고 종료').click();
 await btn('집중 시작').waitFor();
 assert.equal(await timer.innerText(),'01:00');
 assert.deepEqual(errors,[]);
 console.log(width,'passed');
 await p.close();
}
}finally{await browser.close()}
