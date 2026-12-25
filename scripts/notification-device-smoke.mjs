// node scripts/notification-device-smoke.mjs <playwright-core/index.mjs> <output dir> [--webkit] [--before]
import { mkdirSync, writeFileSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';

const {chromium,webkit}=await import(pathToFileURL(resolve(process.argv[2])));
const out=resolve(process.argv[3]);
const apple=process.argv.includes('--webkit'), before=process.argv.includes('--before');
const dist=resolve(before ? out+'/../before-dist' : 'frontend/dist');
mkdirSync(out,{recursive:true});
const base='https://qa.invalid';
const uid=n=>'11111111-1111-4111-8111-'+String(n).padStart(12,'0');
const manifest=JSON.parse(readFileSync(resolve(dist,'manifest.webmanifest'),'utf8'));
assert.equal(manifest.display,'standalone');
for(const key of ['id','start_url','scope']) assert.equal(manifest[key],'/');
for(const icon of [...manifest.icons,{src:'/icons/apple-touch-icon.png',sizes:'180x180'}]){
  const data=readFileSync(resolve(dist,icon.src.split('?')[0].slice(1)));
  assert.equal(data.readUInt32BE(16)+'x'+data.readUInt32BE(20),icon.sizes);
}
const cases=apple ? [['safari',390],['ios',390],['ios',320],['ipad',820]] : [['android',360],['desktop',1366]];
const browser=apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
const results=[], errors=[];
try {
 for(const [mode,width] of cases){
  const ipad=mode==='ipad', installed=mode==='ios'||ipad;
  const page=await browser.newPage({viewport:{width,height:ipad?1080:width<360?680:width>900?900:844},
    locale:'ko-KR', timezoneId:'America/Los_Angeles', hasTouch:mode!=='desktop',isMobile:width<700,
    userAgent:ipad?'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15) AppleWebKit/605.1.15 Version/18.0 Safari/605.1.15':
      apple?'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1':
        mode==='android'?'Mozilla/5.0 (Linux; Android 15) Chrome/145.0.0.0 Mobile Safari/537.36':undefined});
  page.setDefaultTimeout(6000);
  page.on('pageerror',err=>errors.push(err.message));
  await page.context().addCookies([{name:'sr_analytics_v1',url:base,value:'no'}]);
  // Synthetic Web Push/OS bridge. No calls to real providers, permissions or user devices.
  await page.addInitScript(({mode,installed,ipad})=>{
    if(ipad) {
      Object.defineProperty(navigator,'platform',{value:'MacIntel'});
      Object.defineProperty(navigator,'maxTouchPoints',{value:5});
    }
    Object.defineProperty(navigator,'standalone',{value:installed});
    const state=window.qa={grant:'default',prompt:0,subscriptions:0,connections:0,gesture:false,badge:null,local:null};
    let userClick=false;
    document.addEventListener('click',e=>{userClick=e.isTrusted;},true);
    document.addEventListener('click',()=>{userClick=false;});
    Object.defineProperty(window,'Notification',{value:{
      get permission(){return state.grant;},
      requestPermission:async()=>{state.prompt++;state.gesture=userClick;return state.grant='granted';}
    }});
    Object.defineProperty(window,'PushManager',{value:class {}});
    let sub=null;
    const pushManager={getSubscription:async()=>sub,subscribe:async options=>{
      if(!options.userVisibleOnly||options.applicationServerKey.length!==65||state.grant!=='granted')throw Error('subscribe');
      state.subscriptions++;
      return sub={endpoint:'https://web.push.apple.com/qa-device',options,
        unsubscribe:async()=>{sub=null;return true;},toJSON:()=>({keys:{auth:'qa',p256dh:'mock'}})};
    }};
    const registration={pushManager,active:true,showNotification:async(title,opts)=>{state.local={title,...opts};}};
    const sw=new EventTarget();
    sw.register=async()=>{state.connections++;return registration;};
    Object.defineProperty(navigator,'serviceWorker',{value:sw});
    Object.defineProperty(navigator,'setAppBadge',{value:async n=>{state.badge=n;}});
    Object.defineProperty(navigator,'clearAppBadge',{value:async()=>{state.badge=0;}});
  },{installed,mode,ipad});
  let registered=false,unread=1,attempts=0;
  let unavailable='', noticeBody='이번 주 토요일에 만나요.';
  const reminders=['독서 스터디 준비','산책','모임 자료 보내기','주간 정리'].map((title,i)=>({
    id:uid(60+i),title,targetType:['PERSONAL_EVENT','ROUTINE_ENTRY','TASK','TASK'][i],targetId:uid(30+i),
    enabled:true,status:'PENDING',remindAt:'2030-12-19T0'+i+':20:00Z'}));
  await page.route('**/*',route=>{
    const req=route.request(),url=new URL(req.url()),p=url.pathname;
    if(url.origin!==base)return route.abort();
    const json=(body,status=200)=>route.fulfill({json:body,status});
    if(req.isNavigationRequest()||p.startsWith('/assets/')||p.startsWith('/icons/'))
      return route.fulfill({path:resolve(dist,req.isNavigationRequest()?'index.html':p.slice(1))});
    if(p==='/api/me')return json({id:uid(1),displayName:'지우',timeZone:'Asia/Seoul',today:'2026-12-21'});
    if(p==='/api/csrf')return json({headerName:'X-CSRF-TOKEN',token:'qa'});
    if(p==='/api/push/config')return json({publicKey:'A'.repeat(87)});
    if(p==='/api/push/subscriptions'){
      attempts++;
      if(attempts===1)return json({code:'SERVER_ERROR'},503);
      registered=true;
      return json({id:uid(2)},201);
    }
    if(p==='/api/push/subscriptions/'+uid(2)){
      if(req.method()==='DELETE'){registered=false;return route.fulfill({status:204});}
      return route.fulfill({status:registered?204:404});
    }
    if(p==='/api/inbox/unread-count')return json({viewer:uid(1),interactions:unread,notices:1});
    if(p==='/api/teams')return json({items:[{id:uid(3),name:'매주 한 권',role:'MEMBER'}]});
    if(p==='/api/planner/reminders')return json({items:reminders});
    if(p==='/api/planner/reminders/'+uid(60))return json({...reminders[0],anchor:reminders[0].remindAt,reminder:reminders[0]});
    if(p===unavailable)return json({code:'SERVER_ERROR'},503);
    if(p==='/api/notices')return json({items:[{id:uid(4),teamId:uid(3),title:'다음 모임 시각 변경',
      body:noticeBody,createdAt:'2026-12-21T02:00:00Z',readAt:null}],unreadCount:1,nextCursor:null});
    if(p==='/api/interactions')return json({viewer:uid(1),items:['FRIEND_REQUEST','CHEER'].map((kind,i)=>({
      id:uid(10+i),eventId:uid(13+i),teamId:i?uid(3):null,scopeId:uid(16+i),label:i?'매주 한 권':'서윤',
      kind,unread:i===0&&unread>0,happenedAt:i?'2026-12-20T14:59:00Z':'2026-12-20T15:01:00Z'}))});
    return json({},404);
  });
  const btn=name=>page.getByRole('button',{name,exact:true});
  async function snap(name){
    await page.waitForTimeout(180);
    const file=mode+'-'+width+'-'+name;
    await page.screenshot({path:resolve(out,file+'.png'),animations:'disabled'});
    const overflow=await page.evaluate(()=>document.documentElement.scrollWidth-innerWidth);
    results.push({file,overflow});
    if(!before)assert.equal(overflow,0,file);
  }
  try {
    await page.goto(base+'/notifications');
    await page.getByRole('heading',{name:'알림 설정',exact:true}).waitFor();
    await snap('start');
    if(!before){
      assert.equal(await page.locator('meta[name=apple-mobile-web-app-title]').getAttribute('content'),'오늘, 공유함');
      await page.waitForFunction(()=>window.qa.badge===2);
      assert.equal(await page.evaluate(()=>window.qa.prompt),0);
      if(mode==='safari'){
        assert.equal(await btn('이 기기 알림 켜기').count(),0);
        await page.getByText(/홈 화면에 앱을 추가한 뒤/).waitFor();
        await btn('앱 설치').click();
        await page.getByText(/웹 앱으로 열기/).filter({visible:true}).first().waitFor();
        await snap('install');
        await btn('기기 알림').click();
      } else {
        await btn('이 기기 알림 켜기').click();
        await page.getByRole('alert').filter({hasText:/완료하지 못했어요/}).waitFor();
        await btn('이 기기 알림 켜기').click();
        await btn('이 기기 알림 끄기').waitFor();
        assert.equal(attempts,2);
        const qa=await page.evaluate(()=>window.qa);
        assert.ok(qa.gesture);
        assert.equal(qa.prompt,1);
        assert.equal(qa.subscriptions,1);
        await btn('알림 표시 테스트').click();
        await page.getByText(/표시를 요청했어요/).waitFor();
        assert.equal((await page.evaluate(()=>window.qa.local)).data.url,'/notifications');
        await snap('registered');
        if(installed){
          await page.evaluate(()=>{window.qa.grant='denied';window.dispatchEvent(new Event('focus'));});
          await page.getByText(/알림이 차단됐어요/).waitFor();
          await snap('denied');
          await page.evaluate(()=>{window.qa.grant='granted';window.dispatchEvent(new Event('focus'));});
          await btn('이 기기 알림 끄기').waitFor();
        }
        await btn('이 기기 알림 끄기').click();
        await btn('이 기기 알림 켜기').waitFor();
        assert.equal(registered,false);
      }
      await btn('예약 더 보기').click();
      await page.getByText('주간 정리',{exact:true}).waitFor();
      assert.ok((await page.locator('.alert-link').first().innerText()).includes('9:20'));
      assert.ok((await page.getByRole('link',{name:/팀 알림 설정/}).getAttribute('href')).endsWith('#team-reminders'));
      await snap('upcoming');
      await page.getByRole('link',{name:/독서 스터디 준비/}).click();
      await page.getByRole('heading',{name:'독서 스터디 준비'}).waitFor();
    }
    await page.getByRole('link',{name:'알림함',exact:true}).click();
    await page.getByText(/다음 모임 시각 변경/).waitFor();
    await snap('inbox');
    if(!before){
      await page.getByText('읽지 않은 알림 2건').waitFor();
      const panel=page.locator('.inbox-panel');
      assert.deepEqual(await panel.locator('.inbox-day h2').evaluateAll(nodes=>nodes.map(n=>n.id)),
        ['day-2026-12-21','day-2026-12-20'],'group by Seoul midnight even in Los Angeles');
      assert.deepEqual(await panel.locator('.inbox-open').evaluateAll(nodes=>nodes.map(n=>n.getAttribute('aria-label'))),
        ['팀 열기','친구 요청 확인','응원 열기'],'mix both sources in reverse chronological order');
      assert.equal(await panel.locator('.notice-unread').count(),2);
      assert.match(await btn('친구 요청 확인').ariaSnapshot(),/친구 요청 확인/);
      assert.equal(await btn('친구 요청 확인').evaluate(node=>node.getAttribute('aria-describedby').split(' ')
        .map(id=>document.getElementById(id).textContent).join(' ')), '서윤 읽지 않음 친구 요청이 왔어요');
      await btn('안 읽음').click();
      assert.equal(await btn('응원 열기').count(),0);
      await btn('친구 요청 확인').waitFor();
      await btn('읽음').click();
      await btn('응원 열기').waitFor();
      assert.equal(await btn('친구 요청 확인').count(),0);
      assert.equal(await page.getByText('다음 모임 시각 변경').count(),0);
      unread=0;
      await page.evaluate(()=>navigator.serviceWorker.dispatchEvent(new MessageEvent('message',{data:'inbox-changed'})));
      await page.getByText('읽지 않은 알림 1건').waitFor();
      await page.waitForFunction(()=>window.qa.badge===1);
      await btn('전체').click();
      for(const [path,visible,missing] of [['/api/interactions','팀 열기','응원 열기'],['/api/notices','응원 열기','팀 열기']]){
        unavailable=path;
        await btn('알림함 새로고침').click();
        await btn('다시 확인').waitFor();
        assert.ok(await btn(visible).isVisible());
        assert.equal(await btn(missing).count(),0);
        assert.equal(await panel.locator('.inbox-empty').count(),0);
        unavailable='';
        noticeBody='내용이긴공지입니다'.repeat(45);
        await btn('다시 확인').click();
        await btn(missing).waitFor();
        await page.getByText('읽지 않은 알림 1건').waitFor();
      }
      const body=panel.locator('.inbox-body');
      const height=(await body.boundingBox()).height;
      await btn('공지 더 보기').click();
      assert.ok((await body.boundingBox()).height>height);
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      await btn('접기').click();
      assert.equal((await body.boundingBox()).height,height);
      // Character count cannot tell whether a three-line preview clips text.
      noticeBody='1234567890'.repeat(11);
      await btn('알림함 새로고침').click();
      await page.getByText(noticeBody,{exact:true}).waitFor();
      const viewport=page.viewportSize();
      for(const w of [1366,320,1366]){
        await page.setViewportSize({...viewport,width:w});
        await btn('공지 더 보기').waitFor({state:w===320?'visible':'hidden'});
        assert.equal(await body.evaluate(el=>el.scrollHeight>el.clientHeight),w===320);
      }
      await page.setViewportSize(viewport);
    }
    console.log('PASS',mode,width);
  }catch(e){
    console.log(await page.locator('body').innerText(),errors);
    await snap('failure');throw e;
  }finally{await page.close();}
 }
 assert.deepEqual(errors,[]);
} finally {
 writeFileSync(resolve(out,'results.json'),JSON.stringify({results,errors},null,2));
 await browser.close();
}
