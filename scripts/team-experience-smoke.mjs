// node scripts/team-experience-smoke.mjs <playwright-core/index.mjs> <output directory> [--webkit]
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import jsQR from '../frontend/node_modules/jsqr/dist/jsQR.js';

const {chromium,webkit}=await import(pathToFileURL(resolve(process.argv[2])));
const out=resolve(process.argv[3]);
const useWebKit=process.argv.includes('--webkit');
const browser=useWebKit ? await webkit.launch() : await chromium.launch({channel:'chrome', args:['--use-fake-device-for-media-stream']});
const origin='https://qa.invalid';
const team={id:'11111111-1111-4111-8111-111111111111',role:'LEADER',name:'매주 한 권'};
const members=[{membershipId:'22222222-2222-4222-8222-222222222222',accountId:'qa',role:'LEADER',displayName:'봄'},
 {membershipId:'44444444-4444-4444-8444-444444444444',accountId:'a',role:'MEMBER',displayName:'여름'},
 {membershipId:'55555555-5555-4555-8555-555555555555',accountId:'b',role:'MEMBER',displayName:'가을'}];
const teamPath='/teams/'+team.id;
const meeting={id:'33333333-3333-4333-8333-333333333333',teamId:team.id,title:'함께 읽기',status:'UNSCHEDULED',version:1,startsAt:null,callUrl:null};
const meetingPath=teamPath+'/meetings/'+meeting.id;
const errors=[];
try {
 for (const apple of useWebKit ? [true] : [true,false]) {
  const testAudio=apple && !useWebKit;
  let dateSuggestion='2030-02-30T13:00';
  const tab=await browser.newPage({hasTouch:useWebKit,viewport:{width:apple?390:360,height:844},serviceWorkers:'block',
    userAgent:apple?'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1':
      'Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/145.0.0.0 Mobile Safari/537.36'});
  tab.setDefaultTimeout(8500);
  if(apple) await tab.addInitScript(()=>Object.defineProperty(AbortSignal,'any',{value:undefined}));
  if (testAudio) await tab.context().grantPermissions(['microphone'],{origin});
  await tab.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
  tab.on('pageerror', e=>{ errors.push(e.message); console.error(e.stack); });
  let signedIn=false, invite=null, fail=0, checks=0, writes=0, calls=0, aiFail=false, cheers=0;
  const button=name=>tab.getByRole('button',{name,exact:true});
  const shot=async name=>{
    assert.ok(await tab.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
    await tab.screenshot({path:resolve(out,name+'.png')});
  };
  await tab.route('**/*',route=>{
    const req=route.request(),url=new URL(req.url()),p=url.pathname;
    const json=(data,status=200)=>route.fulfill({status,json:data});
    if(url.origin!==origin)return route.abort();
    if(req.isNavigationRequest()||p.startsWith('/assets/')||p.endsWith('.svg')||p.endsWith('.png'))return route.fulfill({path:resolve('frontend/dist',req.isNavigationRequest()?'index.html':p.slice(1))});
    if(p==='/api/me'){
      checks++;
      const status=fail || (signedIn?200:401);fail=0;
      return json({id:'qa',displayName:'봄',today:'2026-12-19',timeZone:'Asia/Seoul'},status);
    }
    if(p==='/api/notices')return json({items:[],unreadCount:0,nextCursor:null});
    if(p==='/api/interactions')return json({viewer:'qa',items:['CHEER','TEAM'].map((kind,i)=>({
      id:'notice'+i,eventId:'event'+i,kind,scopeId:team.id,teamId:team.id,label:team.name,
      happenedAt:'2026-12-19T05:0'+(8-i)+':00Z',unread:true
    }))});
    if(p==='/api/interactions/notice0/read/event0')return route.fulfill({status:204});
    if(p==='/api/csrf')return json({headerName:'X-CSRF-TOKEN',token:'qa'});
    if(p==='/api/today')return json({date:'2026-12-19',timeZone:'Asia/Seoul',meetings:[],events:[],tasks:[],unplannedTasks:[],progress:{done:0,total:0}});
    if(p==='/api'+teamPath)return json({team,members,activeInvitationId:invite?.id??null});
    if(p==='/api'+teamPath+'/meetings') {
      if(req.method()==='POST') {writes++; return json({code:'VALIDATION_FAILED'},400);}
      return json({current:null,recent:[]});
    }
    if(p==='/api'+meetingPath)return json({meeting,materials:[],preparations:[],reminderEnabled:false});
    if(p==='/api'+teamPath+'/invitations'){
      invite={id:'test',inviteUrl:origin+'/invite#token='+'a'.repeat(43),expiresAt:'2030-12-31T11:00:00Z'};
      return json(invite,201);
    }
    if(p==='/api/ai/jobs'&&req.method()==='POST'){
      const data=req.postDataJSON();calls++;
      assert.ok(data.externalConsent);
      if (aiFail === 'limit') return json({status:'FAILED',errorCode:'DAILY_API_LIMIT'},202);
      if (aiFail) return json({code:'SERVER_ERROR'},503);
      return json({status:'REVIEW',result:{proposals:[],fieldSuggestion:data.fieldAssist==='datetime-local'?dateSuggestion:'책 읽기 모임',
        transcriptText:data.audio?'책을 읽자':undefined}},202);
    }
    if(p.endsWith('/board') && req.method()==='POST') { cheers++; return route.fulfill({status:204}); }
    if(p.endsWith('/board'))return json({goals:[],links:[],cheers:[],today:'2026-12-19'});
    if(p.endsWith('/events')||p.includes('entitlement'))return json({},503);
    if (/materials|shared-tasks|availability|live-stages|templates/.test(p)) return json({items:[],viewer:'qa',nextCursor:null});
    return json({},503);
  });
  try {
    await tab.goto(origin);
    if (apple) await shot('install-entry');
    await button('앱 설치').click();
    const guide=tab.getByRole('dialog',{name:'모바일 도움말'});
    await guide.getByText(apple?/홈 화면에 추가/:/브라우저 메뉴/).waitFor();
    await shot(apple?'install-iphone':'install-android');
    await button('안내 닫기').click();
    signedIn=true;
    const todayReady=Promise.all(['/api/today','/api/today/live-stages'].map(path =>
      tab.waitForResponse(response => new URL(response.url()).pathname===path).then(response=>response.finished())));
    await tab.goto(origin+'/today');
    await todayReady;
    await button('앱 설치').waitFor();
    if (!apple) {
      for(const outcome of ['dismissed','accepted']){
        await tab.evaluate(outcome=>window.dispatchEvent(Object.assign(new Event('beforeinstallprompt'),{prompt:async()=>({outcome})})),outcome);
        await button('앱 설치').click();
        await button('앱 설치하기').click();
        if(outcome==='dismissed') await button('안내 닫기').click();
      }
      await button('앱 설치').waitFor({state:'hidden'});
    }
    console.log('PASS #184 install entry',apple?'iPhone':'Android');
    await tab.goto(origin+teamPath);
    await button('첫 회차 만들기').waitFor();
    await shot('team-entry');
    for (const status of [503,401]) {
      const initial=checks;
      fail=status;
      await tab.evaluate(()=>document.dispatchEvent(new Event('visibilitychange')));
      const until=Date.now()+5000;
      while(checks<initial+2&&Date.now()<until) await new Promise(r=>setTimeout(r,100));
      assert.ok(checks>=initial+2);
      await button('첫 회차 만들기').waitFor();
      assert.equal(tab.url(),origin+teamPath);
    }
    console.log('PASS #181 foreground refresh 503 and transient 401');
    await tab.locator('button[data-view="멤버"]').first().click();
    await tab.locator('button[data-view="초대"]').first().click();
    await tab.getByRole('button',{name:/초대 링크 발급/}).click();
    // QRCodeCanvas paints in an effect after the element becomes visible.
    const qr = 'canvas[aria-label="팀 초대 QR 코드"]';
    await tab.waitForFunction(selector => {
      const canvas = document.querySelector(selector);
      return canvas?.getContext('2d').getImageData(0,0,1,1).data[3] === 255;
    }, qr);
    const pixels=await tab.locator(qr).evaluate(c=>Array.from(c.getContext('2d').getImageData(0,0,c.width,c.height).data));
    assert.equal(jsQR(new Uint8ClampedArray(pixels),256,256).data,invite.inviteUrl);
    await shot('invite-qr');
    console.log('PASS #185 QR pixel decode');
    await tab.locator('button[data-view="업무·응원"]').first().click();
    await button('응원').click();
    const recipient=tab.getByRole('combobox',{name:/받는 사람 또는 팀/});
    for(const member of members.slice(1)){
      await recipient.selectOption(member.membershipId);
      await button('응원 보내기').click();
      await tab.getByRole('button', {name:/보냈어요 · [123]초 뒤 다시 보내기/}).waitFor();
    }
    await recipient.selectOption(members[1].membershipId);
    assert.equal(cheers,2);
    assert.equal(await tab.getByRole('button', {name:/보냈어요 · [123]초 뒤 다시 보내기/}).isDisabled(),true);
    assert.equal(await tab.getByText('새 초대 링크를 만들었어요.').count(),0);
    await shot('cheer-cooldown');
    await button('응원 보내기').waitFor();
    assert.equal(await button('응원 보내기').isEnabled(),true);
    console.log('PASS #187 independent cooldown per recipient');
    await tab.locator('button[data-view="회차"]').first().click();
    await button('첫 회차 만들기').click();
    const title=tab.locator('input[data-ai-title]');
    await title.fill('같이 책 읽자');
    if(apple) {
      await button('받아쓰기 · AI').click();
      const review=tab.getByRole('dialog',{name:'받아쓰기와 AI 입력'});
      if (testAudio) {
        await tab.evaluate(() => Object.defineProperty(navigator.mediaDevices, 'getUserMedia', {
          configurable: true, value: async () => { throw new DOMException('Denied','NotAllowedError'); }
        }));
        await button('녹음 시작').click();
        await review.getByText(/마이크를 허용/).waitFor();
        assert.equal(await title.inputValue(),'같이 책 읽자');
        assert.equal(await review.locator('textarea').first().inputValue(),'같이 책 읽자');
        assert.ok(await button('문장 정리하기').isDisabled());
        assert.equal(calls,0);
        await tab.evaluate(() => { delete navigator.mediaDevices.getUserMedia; });
        console.log('PASS #186 microphone denied, request blocked and original intact');
      }
      await review.getByRole('checkbox').check();
      aiFail='limit';
      await button('문장 정리하기').click();
      await review.getByText(/오늘의 AI 사용 한도/).waitFor();
      assert.equal(await title.inputValue(),'같이 책 읽자');
      assert.equal(await review.locator('textarea').first().inputValue(),'같이 책 읽자');
      assert.equal(writes,0);
      await review.locator('textarea').first().fill('새로 쓴 원문');
      assert.ok(await button('문장 정리하기').isDisabled());
      await review.getByRole('checkbox').check();
      console.log('PASS #186 daily limit kept original, changes reset consent');
      aiFail=true;
      await button('문장 정리하기').click();
      await review.getByRole('alert').waitFor();
      await review.getByRole('button',{name:'닫기'}).click();
      aiFail=false;
      assert.equal(await title.inputValue(),'같이 책 읽자');
      assert.equal(writes,0);
      await title.focus();
      console.log('PASS #186 provider failure preserved original');
    }
    await button('받아쓰기 · AI').click();
    const dialog=tab.getByRole('dialog',{name:'받아쓰기와 AI 입력'});
    assert.ok(await button('문장 정리하기').isDisabled());
    if(testAudio) {
      await button('녹음 시작').click();
      await button('녹음 마치기').waitFor();
      assert.equal(await dialog.getByRole('checkbox').count(),0);
      assert.equal(await button('동의하고 받아쓰기').count(),0);
      await new Promise(r=>setTimeout(r,450));
      await button('녹음 마치기').click();
      await button('녹음 버리기').waitFor();
      await button('동의하고 받아쓰기').click();
      await button('받아쓴 원문').waitFor();
    } else {
      await dialog.getByRole('checkbox').check();
      await button('문장 정리하기').click();
    }
    await button('입력칸에 넣기').waitFor();
    await shot(testAudio?'review-audio':'review-ai');
    assert.equal(await title.inputValue(),'같이 책 읽자');
    await button('입력칸에 넣기').click();
    assert.equal(await title.inputValue(),'책 읽기 모임');
    const start=tab.locator('form.meeting-editor input[type=datetime-local]').first();
    if (useWebKit) await start.tap(); else await start.focus();
    console.log('Date control', await start.evaluate(el => [el.getAttribute('type'), el.type]));
    await button('받아쓰기 · AI').click();
    await dialog.locator('textarea').first().fill('다음 모임 오후 한시');
    await dialog.getByRole('checkbox').check();
    await button('값 제안받기').click();
    const result = dialog.getByLabel('반영할 값');
    await dialog.getByRole('alert').waitFor();
    await button('원문 다시 편집').click();
    assert.equal(await dialog.getByRole('alert').count(), 0);
    assert.equal(await dialog.locator('textarea').first().inputValue(), '다음 모임 오후 한시');
    assert.ok(await button('값 제안받기').isDisabled());
    await dialog.getByRole('checkbox').check();
    await button('값 제안받기').click();
    const confirm = button('입력칸에 넣기');
    await dialog.getByRole('alert').waitFor();
    assert.equal(await result.inputValue(), '');
    assert.ok(await confirm.isDisabled());
    assert.equal(await start.inputValue(), '');
    // Native datetime controls prevent typing an invalid day. A text fallback must do its own validation.
    if (await result.evaluate(el => el.type === 'text')) {
      for (const value of ['2030-02-29T13:00', '2030-12-21T24:00', '2030-12-21T13:00Z']) {
        await result.fill(value);
        await confirm.click();
        await dialog.getByRole('alert').waitFor();
        assert.equal(await start.inputValue(), '');
      }
      console.log('PASS #186 text fallback rejects invalid manual dates, times and offsets');
    }
    // A constraint can change while the suggestion is still being edited.
    await result.fill('2032-02-29T23:59');
    await start.evaluate(el => el.setAttribute('max', '2032-02-29T23:58'));
    await confirm.click();
    await dialog.getByRole('alert').waitFor();
    assert.equal(await start.inputValue(), '');
    await start.evaluate(el => el.removeAttribute('max'));
    await confirm.click();
    assert.equal(await start.inputValue(),'2032-02-29T23:59');
    console.log('PASS #186 invalid AI value blocked, leap day correction applied only on confirmation');
    dateSuggestion = '2030-12-21T13:00';
    assert.equal(writes,0);
    await button('지금 시작').click();
    assert.equal(await button('지금 시작').getAttribute('aria-pressed'),'true');
    await button('시간 미정').click();
    assert.equal(await start.inputValue(),'');
    assert.equal(await title.inputValue(),'책 읽기 모임');
    await shot('meeting-time');
    const beforeReturn=checks;
    fail=401;
    await tab.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true})));
    const cutoff=Date.now()+4500;
    while(checks<beforeReturn+2&&Date.now()<cutoff) await new Promise(resolve=>setTimeout(resolve,60));
    assert.ok(checks>=beforeReturn+2);
    await title.waitFor();
    assert.equal(await title.inputValue(),'책 읽기 모임');
    assert.equal(tab.url(),origin+teamPath);
    await shot('after-return');
    console.log('PASS #181 cached page restoration preserves a meeting draft');
    console.log('PASS #182 #186 text, consent, date-time, no auto save', {testAudio,calls});
    await tab.goto(origin+meetingPath+'#live-stage');
    await button('통화 도움말').click();
    await guide.getByText('알림과 마이크 권한 복구').click();
    await shot('call-help');
    await button('안내 닫기').click();
    assert.equal(await tab.getByText(/Android .* 이용 안내/).count(),0);
    console.log('PASS #189 on-demand help');
    await tab.locator('button[data-view="일정"]').first().click();
    await tab.locator('button[data-view="시간 조율"]').first().click();
    await button('내 가능 시각 편집').click();
    const candidate=tab.getByRole('form',{name:'내 가능 시각'}).locator('input[type=datetime-local]').first();
    if (useWebKit) await candidate.tap(); else await candidate.focus();
    await button('받아쓰기 · AI').click();
    await button('값 제안받기').waitFor();
    await shot('coordination-ai');
    await dialog.locator('textarea').first().fill('토요일 오후 한시');
    await dialog.getByRole('checkbox').check();
    await button('값 제안받기').click();
    await confirm.waitFor();
    assert.equal(await result.inputValue(), dateSuggestion);
    assert.equal(await candidate.inputValue(), '');
    await shot('coordination-review');
    await confirm.click();
    assert.equal(await candidate.inputValue(),'2030-12-21T13:00');
    await button('받아쓰기 · AI').waitFor();
    const trigger = await button('받아쓰기 · AI').boundingBox();
    const labelTop = await candidate.evaluate(input => input.labels[0].getBoundingClientRect().top);
    assert.ok(trigger.y+trigger.height <= labelTop, 'the AI button must not cover the time zone label');
    await shot('coordination');
    await candidate.focus();
    await button('받아쓰기 · AI').click();
    const beforeCancel=calls;
    await dialog.getByRole('button',{name:'닫기'}).click();
    assert.equal(await candidate.inputValue(),'2030-12-21T13:00');
    assert.equal(calls,beforeCancel);
    console.log('PASS #186 coordination suggestion and cancel');
    await candidate.focus();
    await button('받아쓰기 · AI').click();
    await dialog.locator('textarea').first().fill('다음 모임');
    await dialog.getByRole('checkbox').check();
    await button('값 제안받기').click();
    await confirm.waitFor();
    await candidate.evaluate(el => { el.value = '2031-12-20T11:00'; });
    await confirm.click();
    await dialog.getByText(/입력칸이 바뀌었어요/).waitFor();
    assert.equal(await candidate.inputValue(),'2031-12-20T11:00');
    await dialog.getByRole('button',{name:'닫기'}).click();
    console.log('PASS #186 stale proposal cannot overwrite a changed input');
    await tab.goto(origin+'/inbox');
    await button('응원 열기').waitFor();
    await button('팀 채팅 열기').waitFor();
    assert.equal(await tab.locator('.notice-row').count(), 2);
    assert.equal(await tab.locator('.inbox-empty').count(), 0);
    assert.ok(await tab.locator('img.brand-logo').first().evaluate(image=>image.naturalWidth>0));
    await shot('interaction-inbox');
    await tab.locator('.notice-unread .inbox-open:enabled').first().waitFor();
    const cheerTitle=await tab.locator('.notice-row strong').first().boundingBox();
    assert.equal(await tab.evaluate(({x,y})=>document.elementFromPoint(x+8,y+8)?.closest('button')?.getAttribute('aria-label'),cheerTitle),'응원 열기');
    await tab.mouse.click(cheerTitle.x+8,cheerTitle.y+8);
    await recipient.waitFor();
    console.log('PASS #188 inbox links to the cheer panel');
    signedIn=false;
    await tab.evaluate(()=>document.dispatchEvent(new Event('visibilitychange')));
    await tab.getByRole('link',{name:'Google로 로그인'}).waitFor();
    assert.equal(await recipient.count(),0);
    console.log('PASS #181 actual expiration hides workspace');
  } catch(e) {
    await tab.screenshot({path:resolve(out,'check-failure.png')});
    throw e;
  }
  await tab.close();
 }
 assert.deepEqual(errors,[]);
} finally {await browser.close();}
