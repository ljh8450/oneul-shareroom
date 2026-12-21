// node scripts/reminder-expiry-smoke.mjs <dist> <playwright-core/index.mjs> <output>
// Synthetic HTTP routes and browser interfaces only. No real browser grant, push, or site request.
import {mkdirSync,readFileSync,writeFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
import {join,resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import assert from 'node:assert/strict';
const [dist,module,output]=process.argv.slice(2).map(path=>resolve(path));
assert(dist && module && output, 'Specify dist, playwright-core/index.mjs and output paths');
mkdirSync(output,{recursive:true});
const origin='https://notice-fixture.invalid';
const sha=file=>createHash('sha256').update(readFileSync(file)).digest('hex');
const main=readFileSync(join(dist,'index.html'),'utf8').match(/src="\/(assets\/index-[A-Za-z0-9_-]+\.js)"/)[1];
const javascript=sha(join(dist,main));
const {chromium}=await import(pathToFileURL(module));
const uid=n=>'11111111-1111-4111-8111-'+String(n).padStart(12,'0');
const now=Date.parse('2026-12-22T01:00:00.000Z');
const time=minutes=>new Date(now+minutes*60000).toISOString();
const actor=uid(1),reminderId=uid(2),task=uid(3);
const details='/personal-reminders/'+reminderId;
const settings='/notifications';
const subscriptions='/api/push/subscriptions';
const reminders='/api/planner/reminders';
const title='오전 독서 계획';
const report={issue:211,case:'E12',javascript,started:new Date().toISOString(),
  context:'headless Chrome, route-only, mocked Notification / PushManager / service worker / permissions',
  syntheticTime:time(0),viewports:[]};
const target=join(output,'result.json');
const registrationMessage='모든 기기의 수신 주소가 만료됐어요. 수신 기기 설정에서 알림을 다시 켜 주세요.';
const userDevice='수신 기기 설정';
const off='이 기기 알림 꺼짐',on='이 기기 알림 켜짐';
const statusText={denied:'알림이 차단됐어요.',off:'이 기기에 알림이 등록되지 않았어요.',
  unavailable:'기기 알림 상태를 확인하지 못했어요.',registered:'이 기기에서 알림을 받을 수 있어요.'};

function browserDouble(){
  const read=()=>JSON.parse(localStorage.getItem('lab')??'null')??{
    grant:'denied',prompt:0,browserAddresses:0,current:null,released:[],display:0
  };
  const save=x=>localStorage.setItem('lab',JSON.stringify(x));
  const permission=new EventTarget();
  Object.defineProperty(navigator,'permissions',{value:{query:async()=>permission}});
  Object.defineProperty(window,'Notification',{value:{
    get permission(){return read().grant;},
    requestPermission:async()=>{const x=read();x.prompt++;save(x);return 'denied';}
  }});
  Object.defineProperty(window,'PushManager',{value:class {}});
  const current=()=>{
    const id=read().current;
    if(!id)return null;
    return {
      endpoint:'https://mock.invalid/push/'+id,
      options:{applicationServerKey:new Uint8Array(65)},
      toJSON:()=>({keys:{auth:'fake',p256dh:'fake'}}),
      unsubscribe:async()=>{
        const x=read();
        if(x.current!==id)return false;
        x.current=null;x.released.push(id);save(x);
        return true;
      }
    };
  };
  const registration={active:true,pushManager:{
    getSubscription:async()=>current(),
    subscribe:async options=>{
      const x=read();
      if(x.grant!=='granted'||x.current||options.userVisibleOnly!==true||options.applicationServerKey?.length!==65)
        throw Error('unexpected fake subscription');
      x.current=++x.browserAddresses;
      save(x);
      return current();
    }
  },showNotification:async()=>{const x=read();x.display++;save(x);throw Error('not part of this test');}};
  const bridge=new EventTarget();
  bridge.register=async()=>registration;
  bridge.ready=Promise.resolve(registration);
  Object.defineProperty(navigator,'serviceWorker',{value:bridge});
  Object.defineProperty(navigator,'setAppBadge',{value:async()=>{}});
  Object.defineProperty(navigator,'clearAppBadge',{value:async()=>{}});
  window.fixture={
    read,
    grant:value=>{const x=read();x.grant=value;save(x);}
  };
}
async function test(browser,width){
  const mobile=width===360;
  const view={width,height:mobile?844:900,actions:[],requests:[],externalAttempts:0,consoleErrors:0,unexpectedWrites:0};
  report.viewports.push(view);
  const ctx=await browser.newContext({viewport:{width,height:view.height},
    isMobile:mobile,hasTouch:mobile,locale:'ko-KR',timezoneId:'Asia/Seoul',
    userAgent:mobile?'Mozilla/5.0 (Linux; Android 15) Chrome/145.0.0.0 Mobile Safari/537.36':undefined});
  const step=(name,fields={})=>{view.actions.push({name,...fields});console.log(width,name);};
  const server={active:null,revoked:false,failLookup:false,failRegister:false,offset:30,status:'PENDING',
    failDetail:false,conflict:false,cancelHold:Promise.withResolvers(),
    actor,returnedId:reminderId,detailReads:0,
    canceled:false,completed:false,post:[],staleAddressReuse:0};
  const reminder=()=>({
    id:server.returnedId,title,targetId:task,targetType:'TASK',
    enabled:!server.canceled,remindAt:server.canceled?null:time(server.offset),
    status:server.canceled?'DISABLED':server.status
  });
  try{
    await ctx.addCookies([{name:'sr_analytics_v1',url:origin,value:'no'}]);
    await ctx.addInitScript(browserDouble);
    await ctx.route('**/*',async route=>{
      const request=route.request(),url=new URL(request.url()),p=url.pathname,method=request.method();
      const json=(body,status=200)=>route.fulfill({json:body,status});
      if(url.origin!==origin){view.externalAttempts++;return route.abort();}
      if(request.isNavigationRequest() && [details,settings].includes(p))return route.fulfill({path:join(dist,'index.html')});
      if(/^\/(assets|icons)\/[a-zA-Z0-9_.-]+$/.test(p))return route.fulfill({path:join(dist,p.slice(1))});
      if(p==='/api/logout' && method==='POST'){
        server.actor=null;
        return route.fulfill({status:204});
      }
      if(!server.actor)return json({code:'AUTH_REQUIRED'},401);
      if(p==='/api/me')return json({id:server.actor,displayName:server.actor===actor?'합성 사용자':'테스트 동료',timeZone:'Asia/Seoul',today:'2026-12-22',guidePending:false});
      if(p==='/api/csrf')return json({headerName:'X-CSRF-TOKEN',token:'mock'});
      if(p==='/api/push/config')return json({publicKey:'A'.repeat(87)});
      if(p==='/api/inbox/unread-count')return json({viewer:server.actor,interactions:0,notices:0});
      if(p==='/api/teams')return json({items:[]});
      if(p===subscriptions&&method==='POST'){
        const nth=Number(request.postDataJSON().endpoint.split('/').at(-1));
        if(nth===1 && server.revoked)server.staleAddressReuse++;
        const status=server.conflict?409:server.failRegister?503:201;
        server.post.push({address:nth,status});
        view.requests.push({method,registration:nth,status});
        if(server.conflict){
          server.conflict=false;
          return json({code:'PUSH_ENDPOINT_CONFLICT'},409);
        }
        if(server.failRegister)return json({code:'SERVER_ERROR'},503);
        server.active=nth;
        return json({id:uid(20+nth)},201);
      }
      if(p.startsWith(subscriptions+'/')){
        const nth=[1,2,3,4,5].find(i=>p===subscriptions+'/'+uid(20+i))??0;
        const status=server.failLookup?503:nth===server.active?204:404;
        if(status===204 && method==='DELETE')server.active=null;
        view.requests.push({method,registration:nth,status});
        return status===204?route.fulfill({status}):json({code:status===404?'NOT_FOUND':'SERVER_ERROR'},status);
      }
      if(p===reminders)return json({items:server.completed?[]:[reminder()]});
      if(p===reminders+'/'+reminderId){
        server.detailReads++;
        if(server.failDetail)return json({code:'SERVER_ERROR'},503);
        if(server.canceled||server.completed||server.actor!==actor)return json({code:'NOT_FOUND'},404);
        return json({title,anchor:time(90),targetType:'TASK',targetId:task,reminder:reminder()});
      }
      if(p===reminders+'/TASK/'+task&&method==='PUT'){
        const change=request.postDataJSON();
        if(change.enabled===false && change.remindAt===null){
          await server.cancelHold.promise;
          server.canceled=true;
          return json(reminder());
        }
      }
      if(method!=='GET')view.unexpectedWrites++;
      return json({},404);
    });
    const page=await ctx.newPage();
    page.setDefaultTimeout(4500);
    page.on('pageerror',()=>view.consoleErrors++);
    await page.clock.setFixedTime(new Date(now));
    const btn=name=>page.getByRole('button',{name,exact:true});
    const card=page.locator('.device-status');
    const push=card.locator('.push-status');
    const back=card.getByRole('link',{name:'개인 알림으로 돌아가기'});
    const form=page.locator('.reminder-form');
    const device=form.locator('.reminder-device');
    const goto=route=>page.goto(origin+route);
    const shot=async(name,element)=>{
      const overflow=await page.evaluate(()=>Math.max(0,document.documentElement.scrollWidth-innerWidth));
      assert.equal(overflow,0,name+' overflow');
      await element.screenshot({path:join(output,width+'-'+name+'.png'),animations:'disabled'});
    };
    const settingsState=async kind=>{
      await card.locator('[data-state="'+kind+'"]').filter({hasText:statusText[kind]}).waitFor();
      return (await push.innerText()).trim();
    };
    const goSettings=async()=>{
      await device.getByRole('link',{name:userDevice}).click();
      await page.waitForURL(origin+settings);
    };
    async function detail(label,expected,registration,photo){
      await goto(details);
      await form.locator(':scope > p').first().filter({hasText:' · '+expected}).waitFor();
      await device.getByText(registration,{exact:true}).waitFor();
      const link=device.getByRole('link',{name:userDevice});
      assert.equal(await link.getAttribute('href'),settings);
      assert(await link.isVisible());
      const panel=await form.innerText();
      assert(!/읽었|읽음|기기 표시 완료|수신 완료/.test(panel));
      const heading=(await form.locator(':scope > p').first().innerText()).trim();
      const state=await device.locator('span').innerText();
      step(label,{minutesSinceDue:-server.offset,status:reminder().status,heading,state,settingsLink:true,
        specificReregistration:/다시 등록|재등록|수신 주소|등록이 필요/.test(panel)});
      if(photo)await shot(photo,form);
      assert.equal(/다시 등록|재등록|수신 주소|등록이 필요/.test(panel),registration===registrationMessage);
    }

    await goto(settings);
    const denied=await settingsState('denied');
    assert(denied.includes('브라우저 사이트 설정'));
    assert.equal(await btn('이 기기 알림 켜기').count(),0);
    await shot('01-denied',card);
    await page.evaluate(()=>window.fixture.grant('granted'));
    await card.getByRole('button',{name:'다시 확인'}).click();
    await settingsState('off');
    assert.equal(server.post.length,0);
    step('denied_rechecked',{guidance:denied,automaticRegistrations:0});
    await btn('이 기기 알림 켜기').click();
    await settingsState('registered');
    await page.getByRole('link',{name:new RegExp(title)}).click();
    await page.waitForURL(origin+details);
    await device.getByText(on,{exact:true}).waitFor();
    assert((await form.innerText()).includes(' · 예약'));
    step('scheduled_before_due',{futureLink:true,firstRegistration:1});
    // Keep the same document open as the due time passes, including an unsaved edit.
    const input=form.locator('input[type=datetime-local]');
    const draft='2026-12-22T11:20';
    await input.fill(draft);
    const refresh=btn('상태 새로고침');
    async function refreshStatus(label){
      const response=page.waitForResponse(res=>res.url()===origin+reminders+'/'+reminderId);
      await refresh.click();
      assert.equal((await response).status(),server.failDetail?503:200);
      await form.getByText(label,{exact:false}).first().waitFor();
      assert.equal(await input.inputValue(),draft);
    }
    server.offset=-5;server.active=null;server.revoked=true;
    server.status='REGISTRATION_REQUIRED';
    await refreshStatus(registrationMessage);
    server.failDetail=true;
    await refreshStatus('최신 상태를 확인하지 못했어요.');
    server.failDetail=false;
    server.offset=-60;server.status='EXPIRED';
    await refreshStatus(' · 만료');
    assert.equal(await form.getByText(registrationMessage).count(),0);
    assert.equal(await form.getByRole('alert').count(),0);
    assert.equal(server.post.length,1);
    step('refresh_in_place',{gone:true,failedRead:503,expired:true,unsavedInputRetained:true});
    server.offset=-5;server.status='PENDING';
    // A missing local subscription alone cannot establish whether another device was accepted.
    await detail('legacy_pending','예약',off);
    server.status='UNKNOWN';
    await detail('unknown_not_expired','예약',off);
    server.status='DELIVERED';
    await detail('other_device_accepted','푸시 접수',off,'03-accepted-elsewhere');
    server.status='EXPIRED';server.offset=-65;
    await detail('delivery_window_expired','만료',off,'04-expired');
    server.status='REGISTRATION_REQUIRED';server.offset=-5;
    await detail('only_address_gone','기기 재등록 필요',registrationMessage,'02-gone');
    await goSettings();
    await settingsState('off');
    await page.getByText('예약된 개인 알림이 없어요.',{exact:true}).waitFor();
    assert.equal(await back.getAttribute('href'),details);
    await page.getByRole('link',{name:'알림 설정',exact:true}).click();
    await back.waitFor();
    assert.equal(server.post.length,1);
    step('settings_after_gone',{off:true,overdueListed:false,automaticRegistrations:0});
    await shot('05-off',card);
    // A status check can fail without making the previous registration safe to use.
    server.failLookup=true;
    await back.click();
    await page.waitForURL(origin+details);
    await device.getByText(registrationMessage).waitFor();
    await goSettings();
    await settingsState('unavailable');
    await shot('06-unavailable',card);
    server.failLookup=false;
    await card.getByRole('button',{name:'다시 확인'}).click();
    await settingsState('off');
    assert.equal(server.post.length,1);
    step('lookup_503_rechecked',{automaticRegistrations:0});
    server.failRegister=true;
    await btn('이 기기 알림 켜기').click();
    await card.getByRole('alert').filter({hasText:'완료하지 못했어요.'}).waitFor();
    await shot('07-retry',card);
    server.failRegister=false;
    await btn('이 기기 알림 켜기').click();
    await settingsState('registered');
    await shot('08-reregistered',card);
    assert.deepEqual(server.post,[{address:1,status:201},{address:2,status:503},{address:2,status:201}]);
    assert.equal(server.staleAddressReuse,0);
    assert.equal(server.active,2);
    const reads=server.detailReads;
    server.status='PENDING';
    await back.click();
    await page.waitForURL(origin+details);
    await device.getByText(on,{exact:true}).waitFor();
    assert(server.detailReads>reads);
    assert((await form.innerText()).includes(' · 예약'));
    assert(!(await form.innerText()).includes('재등록'));
    await shot('09-active-again',form);
    step('returned_to_same_item',{freshRead:true,registrationActive:true,acceptedClaimed:false});
    server.status='DELIVERED';
    await detail('accepted_after_recovery','푸시 접수',on);
    const browserState=await page.evaluate(()=>window.fixture.read());
    assert.equal(browserState.prompt,0);
    assert.equal(browserState.display,0);
    assert.deepEqual(browserState.released,[1]);
    assert.equal(browserState.browserAddresses,2);
    assert.equal(browserState.current,2);
    assert(view.requests.some(r=>r.method==='GET' && r.registration===2 && r.status===204));
    step('manual_recovery',{registrationHttp:server.post.map(s=>s.status),oldAddressReuse:0,oldLocalReleases:1,
      subscriptionsCreated:2,realPermissions:0,mockPrompts:0,notificationRequests:0});
    // Lose only the local receipt. The browser still has the address revoked by the provider.
    await page.evaluate(()=>localStorage.removeItem('shareroom:push-device'));
    server.active=null;server.status='REGISTRATION_REQUIRED';
    await detail('receipt_missing','기기 재등록 필요',registrationMessage);
    await goSettings();
    await settingsState('off');
    assert.equal(server.post.length,3);
    server.failRegister=true;
    await btn('이 기기 알림 켜기').click();
    await card.getByRole('alert').filter({hasText:'완료하지 못했어요.'}).waitFor();
    server.failRegister=false;
    await btn('이 기기 알림 켜기').click();
    await settingsState('registered');
    assert.deepEqual(server.post.slice(3),[{address:3,status:503},{address:3,status:201}]);
    assert.deepEqual(await page.evaluate(()=>window.fixture.read().released),[1,2]);
    assert.equal(await page.evaluate(()=>localStorage.getItem('shareroom:push-enrollment')),null);
    step('orphan_rotated',{orphanPost:0,issuedOnce:true,freshAddressResponses:[503,201]});
    server.active=null;server.conflict=true;
    await goto(settings);
    await settingsState('off');
    await btn('이 기기 알림 켜기').click();
    await settingsState('registered');
    assert.deepEqual(server.post.slice(5),[{address:4,status:409},{address:5,status:201}]);
    assert.deepEqual(await page.evaluate(()=>window.fixture.read().released),[1,2,3,4]);
    step('conflict_rotated',{replacements:1,responses:[409,201]});
    server.status='PENDING';server.offset=30;
    await detail('cancel_target','예약',on);
    try{
      const saving=page.waitForRequest(req=>req.method()==='PUT' && req.url()===origin+reminders+'/TASK/'+task);
      await btn('이 항목 알림 끄기').click();
      await saving;
      assert(await refresh.isDisabled());
    } finally {
      server.cancelHold.resolve();
    }
    await form.getByText('알림 꺼짐',{exact:true}).waitFor();
    await goto(details);
    await page.getByRole('alert').filter({hasText:'이 계정에서 항목을 열 수 없어요.'}).waitFor();
    assert.equal(await form.count(),0);
    server.canceled=false;server.completed=true;
    await goto(details);
    await page.getByRole('alert').filter({hasText:'이 계정에서 항목을 열 수 없어요.'}).waitFor();
    assert.equal(await form.count(),0);
    step('canceled_or_completed',{refreshBlockedDuringSave:true,cancellation:'알림 꺼짐',reloadHttp:[404,404],formsAfter:0,newRegistrations:0});

    // No return target can be supplied via the location or an invalid API value.
    server.completed=false;server.status='REGISTRATION_REQUIRED';
    server.active=null;server.offset=-8;
    server.returnedId=reminderId+'/../outside';
    await detail('malformed_id','기기 재등록 필요',registrationMessage);
    await goSettings();
    await settingsState('off');
    assert.equal(await back.count(),0);
    await goto(settings+'#reminder-'+reminderId);
    await settingsState('off');
    assert.equal(await back.count(),0);
    server.returnedId=reminderId;
    const returnAvailable=async()=>{
      await detail('expires_again','기기 재등록 필요',registrationMessage);
      await goSettings();
      await settingsState('off');
      await back.waitFor();
      assert.equal(await back.getAttribute('href'),details);
    };
    await returnAvailable();
    server.actor=uid(9);
    await page.evaluate(()=>document.dispatchEvent(new Event('visibilitychange')));
    await page.getByText(/테스트 동료님/).first().waitFor({state:'attached'});
    await settingsState('off');
    assert.equal(await back.count(),0);
    await goto(details);
    await page.getByRole('alert').filter({hasText:'이 계정에서 항목을 열 수 없어요.'}).waitFor();
    assert.equal(await form.count(),0);
    server.actor=actor;
    await returnAvailable();
    await btn('로그아웃').click();
    await page.getByText('로그아웃했어요.',{exact:true}).waitFor();
    assert(await page.evaluate(id=>![location.href,JSON.stringify(history.state),JSON.stringify(localStorage),
      JSON.stringify(sessionStorage)].some(value=>value.includes(id)),reminderId));
    server.actor=uid(9);
    await goto(settings);
    await settingsState('off');
    assert.equal(await back.count(),0);
    step('scoped_return',{invalidId:false,locationOverride:false,otherAccountLink:false,otherAccountDetail:404,
      storedAfterLogout:false,returnAfterRelogin:false});
    assert.equal(server.post.length,7);
    assert.equal(view.unexpectedWrites,0);
    assert.equal(view.consoleErrors,0);
    assert.equal(view.externalAttempts,0);
    view.complete=true;
  }finally{server.cancelHold.resolve();await ctx.close();}
}

const browser=await chromium.launch({channel:'chrome',headless:true,args:[
  '--disable-background-networking','--disable-component-update','--disable-sync','--host-resolver-rules=MAP * ~NOTFOUND',
  '--disable-extensions','--disable-default-apps','--renderer-process-limit=2'
]});
try{
  report.chrome=browser.version();
  for(const width of [360,1366])await test(browser,width);
  report.result='PASS';
  report.recoveryAndStatusChecks='PASS';
  report.allExpiredSpecificGuidance='PASS';
}catch(error){
  report.result='INCOMPLETE';
  report.reason=error.name;
  report.at=String(error.stack).match(/reminder-expiry-smoke\.mjs:\d+/)?.[0];
  throw error;
}finally{
  await browser.close();
  report.finished=new Date().toISOString();
  writeFileSync(target,JSON.stringify(report,null,2)+'\n');
  console.log(report.result);
}
