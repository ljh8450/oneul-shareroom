// Run from repository root with <playwright-core/index.mjs> <output> [before].
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const output = resolve(process.argv[3]);
const before = process.argv[4] === 'before';
const browser = await chromium.launch({ channel: 'chrome' });
const me = '11111111-1111-4111-8111-111111111111', peer = '22222222-2222-4222-8222-222222222222';
const team = '/teams/' + me, meeting = team + '/meetings/' + peer;
const group = { id: me, name: '월요 독서 모임', role: 'LEADER' };
const members = [me, peer].map((id,i) => ({ membershipId: id, accountId: id, displayName: i ? '민서' : '지우', role: i ? 'MEMBER' : 'LEADER' }));
const record = { id: peer, teamId: me, title: '12월의 책 이야기', status: 'SCHEDULED', startsAt: '2026-12-14T10:00:00Z', version: 1 };
const messages = ['이번 주에 읽은 부분 중에 어떤 장이 제일 좋았어요?', '저는 마지막 장이요. 🌿', '기억에 남는 문장을 하나씩 골라 볼까요?', '좋아요! 제가 먼저 준비해 볼게요.', '그럼 다음 모임은 월요일 저녁 어때요?', '7시부터 가능해요.', '저도 좋아요. 월요일에 만나요!'];
const history = (scope, count) => ({viewer: me, items: Array.from({length:count}, (_,i) => ({
 id: scope+i, sequence:i+1, authorMembershipId:i%2?me:peer, mine:!!(i%2), name:i%2?'지우':'민서', body:messages[i%messages.length],
 createdAt:'2026-12-14T10:'+String(i).padStart(2,'0')+':00Z',
})).reverse(), nextCursor:null});
const data = {
 '/api/csrf':{token:'fixture',headerName:'X-CSRF-TOKEN'},
 '/api/me':{ id:me, displayName:'지우', timeZone:'Asia/Seoul', today:'2026-12-14' },
 '/api/inbox/unread-count':{viewer:me,notices:0,interactions:0},
 '/api/teams':{items:[group]}, ['/api'+team]:{team:group,members},
 ['/api'+team+'/meetings']:{current:record,recent:[]}, ['/api'+team+'/materials']:{items:[]},
 ['/api'+team+'/board']:{goals:[],links:[],cheers:[],today:'2026-12-14'},
 ['/api'+meeting]:{meeting:record,materials:[],preparations:[],reminderEnabled:false},
 ['/api'+meeting+'/stage']:{status:'NOT_STARTED',slide:null}, ['/api'+meeting+'/followup-agenda']:{items:[]},
 ['/api'+meeting+'/shared-tasks']:{items:[]}, ['/api'+meeting+'/chat/notice-source']:{message:null},
 ['/api'+meeting+'/chat']:history('call',14), ['/api'+team+'/chat']:history('team',7),
 '/api/friends/invitations':{token:'a'.repeat(43)},
 '/api/friends':{viewer:me,items:['민서','준호','하늘','유진'].map((displayName,i)=>({id:peer+i,displayName,note:i===0?'저녁 스터디':null,status:'FRIEND'}))},
 ['/api/friends/'+peer+'0/chat']:history('friend',7), ['/api/friends/'+peer+'1/chat']:history('other',0),
};
async function checkMicIcon(button,primary) {
  const icon=await button.locator('svg[aria-hidden="true"]').boundingBox();
  assert.ok(icon && icon.width>=16 && icon.height>=16,'visible microphone icon');
  if(primary) {
    assert.ok(Math.abs(icon.x+icon.width/2-primary.x-primary.width/2)<=1 &&
      Math.abs(icon.y+icon.height/2-primary.y-primary.height/2)<=1,'microphone centered in action button');
  }
}
async function checkAction(tab,canSend) {
  const button=name=>tab.getByRole('button',{name,exact:true});
  const mic=button('받아쓰기 · AI'),send=button('채팅 보내기');
  const action=canSend?send:mic;
  await action.and(tab.locator('button:enabled')).waitFor();
  assert.equal(await (canSend?mic:send).count(),0,'only one chat action is available');
  assert.ok(await action.isEnabled());
  const [plus,field,primary]=await Promise.all([button('첨부 및 도구'),tab.getByLabel('채팅 메시지'),action].map(item=>item.boundingBox()));
  if(!canSend)await checkMicIcon(mic,primary);
  assert.ok(plus.x+plus.width<=field.x+1 && field.x+field.width<=primary.x+1,'attachment, message and action order');
  for(const box of [plus,primary]) {
    assert.ok(box.width>=44 && box.height>=44,'chat touch target');
    assert.ok(Math.abs(box.y+box.height-field.y-field.height)<=2,'buttons align with bottom of field');
  }
  return primary;
}

async function checkComposer(tab,width,button,posts) {
  const editor=tab.getByLabel('채팅 메시지');
  const dialog=tab.getByRole('dialog',{name:'받아쓰기와 AI 입력'});
  const empty=await checkAction(tab,false);
  await editor.fill('   ');
  await editor.press('Control+Enter');
  await checkAction(tab,false);
  await editor.fill('');
  await button('받아쓰기 · AI').click();
  await dialog.getByRole('button',{name:'녹음 시작'}).waitFor();
  await dialog.getByLabel('직접 입력').fill('월요일에 보자');
  assert.ok(await button('문장 정리하기').isDisabled());
  assert.deepEqual(posts,[]);
  await dialog.getByRole('checkbox').check();
  await button('문장 정리하기').click();
  await button('입력칸에 넣기').click();
  await dialog.waitFor({state:'hidden'});
  assert.equal(await editor.inputValue(),'월요일에 만나요.');
  const ready=await checkAction(tab,true);
  assert.ok(Math.abs(empty.x-ready.x)<=1 && Math.abs(empty.width-ready.width)<=1,'action swaps in place');
  await tab.screenshot({path:resolve(output,'send-'+width+'.png')});
  await button('첨부 및 도구').click();
  await checkMicIcon(button('받아쓰기 · AI'));
  await button('받아쓰기 · AI').click();
  assert.equal(await dialog.getByLabel('직접 입력').inputValue(),'월요일에 만나요.');
  await tab.keyboard.press('Escape');
  await dialog.waitFor({state:'hidden'});
  assert.equal(await editor.inputValue(),'월요일에 만나요.');
  assert.deepEqual(posts,['assist'],'draft never sends automatically');
  await button('채팅 보내기').click();
  await checkAction(tab,false);
  assert.equal(await editor.inputValue(),'');
  assert.deepEqual(posts,['assist','월요일에 만나요.']);
  await button('첨부 및 도구').click();
  const pick=tab.waitForEvent('filechooser');
  await button('파일').click();
  await (await pick).setFiles({name:'memo.txt',mimeType:'text/plain',buffer:Buffer.from('메모')});
  await checkAction(tab,true);
  await button('채팅 보내기').click();
  await checkAction(tab,false);
  assert.equal(await button('첨부 취소').count(),0);
  assert.deepEqual(posts,['assist','월요일에 만나요.','file']);
  console.log('composer passed',width);
}
async function checkSending(tab,room,width) {
  const path='**/api/**/chat';
  const response=Promise.withResolvers();
  const hold=async route=>{
    if(route.request().method()!=='POST')return route.fallback();
    await response.promise;
    return route.fulfill({status:204});
  };
  await tab.route(path,hold);
  const editor=tab.getByLabel('채팅 메시지');
  const spinner=tab.locator('.chat-editor .spinner');
  const status=tab.locator('.chat-editor').getByRole('status');
  await editor.fill('응답 대기');
  const action=await checkAction(tab,true);
  const feed=await tab.locator('.chat-feed').boundingBox();
  await tab.getByRole('button',{name:'채팅 보내기'}).click();
  try {
    await spinner.waitFor();
    assert.equal(await status.textContent(),'메시지 보내는 중');
    assert.ok(await status.evaluate(el=>getComputedStyle(el).clipPath!=='none'));
    assert.equal(await tab.getByText('보내는 중…',{exact:true}).count(),0);
    assert.deepEqual(await tab.locator('.chat-feed').boundingBox(),feed,'sending keeps chat height');
    const ring=await spinner.evaluate(el=>getComputedStyle(el).animationName);
    assert.notEqual(ring,'none');
    const box=await spinner.boundingBox();
    assert.ok(Math.abs(box.x+box.width/2-action.x-action.width/2)<=1 &&
      Math.abs(box.y+box.height/2-action.y-action.height/2)<=1,'spinner replaces send icon in place');
    await tab.screenshot({path:resolve(output,room+'-sending-'+width+'.png')});
    await tab.emulateMedia({reducedMotion:'reduce'});
    assert.equal(await spinner.evaluate(el=>getComputedStyle(el).animationName),'none');
  } finally {
    response.resolve();
    await tab.emulateMedia({reducedMotion:'no-preference'});
    await tab.unroute(path,hold);
  }
  await checkAction(tab,false);
  assert.equal(await status.textContent(),'');
  assert.equal(await spinner.count(),0);
  console.log('PASS send indicator, stable layout, accessible status and reduced motion',room,width);
}
async function checkRotationAndRetry(tab,button) {
  const editor=tab.getByLabel('채팅 메시지');
  await editor.fill('회전 전 초안');
  await button('첨부 및 도구').click();
  const pick=tab.waitForEvent('filechooser');
  await button('파일').click();
  await (await pick).setFiles({name:'메모.txt',mimeType:'text/plain',buffer:Buffer.from('회전')});
  await tab.setViewportSize({width:844,height:390});
  await tab.locator('dialog.friend-conversation[open]:not(:modal)').waitFor();
  await button('첨부 및 도구').click();
  await button('받아쓰기 · AI').click();
  const dialog=tab.getByRole('dialog',{name:'받아쓰기와 AI 입력'});
  await dialog.getByLabel('직접 입력').fill('회전 중 받아쓰기');
  await tab.setViewportSize({width:390,height:844});
  await tab.locator('.chat-dock').waitFor();
  await dialog.getByRole('button',{name:'녹음 시작'}).click({trial:true});
  assert.equal(await dialog.getByLabel('직접 입력').inputValue(),'회전 중 받아쓰기');
  await dialog.getByRole('button',{name:'닫기'}).click();
  await tab.locator('.chat-dock:modal').waitFor();
  assert.equal(await editor.inputValue(),'회전 전 초안');
  await button('첨부 취소').click();
  console.log('PASS rotation preserved file, text and voice editor');

  const responses=[],keys=[],bodies=[];
  const path='**/api/friends/*/chat';
  const intercept=async route=>{
    if(route.request().method()!=='POST')return route.fallback();
    keys.push(route.request().headers()['idempotency-key']);
    bodies.push(route.request().postDataJSON().body);
    const status=await responses.shift().promise;
    return route.fulfill(status===204?{status}:{status,json:{code:'SERVER_ERROR'}});
  };
  await tab.route(path,intercept);
  const first=Promise.withResolvers(),second=Promise.withResolvers(),retry=Promise.withResolvers();
  responses.push(first,second,retry);
  const spinner=tab.locator('.chat-editor .spinner');
  await editor.fill('첫 문장');
  await button('채팅 보내기').click();
  await spinner.waitFor();
  assert.equal(await editor.inputValue(),'');
  await editor.pressSequentially('second');
  first.resolve(204);
  await checkAction(tab,true);
  assert.equal(await editor.inputValue(),'second');
  await button('채팅 보내기').click();
  await spinner.waitFor();
  await editor.fill('세 번째 문장');
  second.resolve(503);
  await spinner.waitFor({state:'hidden'});
  await button('다시 보내기').click();
  await spinner.waitFor();
  retry.resolve(204);
  await checkAction(tab,true);
  assert.equal(await editor.inputValue(),'세 번째 문장');
  assert.deepEqual(bodies,['첫 문장','second','second']);
  assert.ok(keys[1] && keys[1]===keys[2] && keys[0]!==keys[1]);
  const dropped = Promise.withResolvers(), repeated = Promise.withResolvers();
  responses.push(dropped, repeated);
  await button('채팅 보내기').click();
  await spinner.waitFor();
  await editor.fill('다음 입력');
  dropped.resolve(503);
  await button('이전 메시지 버리기').click();
  await editor.fill('세 번째 문장');
  await button('채팅 보내기').click();
  await spinner.waitFor();
  repeated.resolve(204);
  await spinner.waitFor({state:'hidden'});
  assert.deepEqual(bodies.slice(3),['세 번째 문장','세 번째 문장']);
  assert.ok(keys[3] && keys[4] && keys[3] !== keys[4]);
  console.log('PASS explicitly discarded draft does not suppress a new identical message');
  for (const choice of ['이전 요청 재시도','새로 보내기']) {
    const lost=Promise.withResolvers(),confirmed=Promise.withResolvers();
    responses.push(lost,confirmed);
    const start=keys.length;
    await editor.fill('네');
    await button('채팅 보내기').click();
    lost.resolve(503);
    await tab.locator('.chat-error').waitFor();
    await tab.goto('https://qa.invalid/friends');
    await tab.locator('.friend-contact').first().click();
    await editor.fill('네');
    await button('채팅 보내기').click();
    const options=tab.getByRole('group',{name:'같은 메시지 확인'});
    await options.waitFor();
    assert.equal(keys.length,start+1,'no POST before an explicit choice');
    await editor.fill('다음 답장');
    await options.getByRole('button',{name:choice,exact:true}).click();
    confirmed.resolve(204);
    await options.waitFor({state:'hidden'});
    await checkAction(tab,true);
    assert.equal(keys.length,start+2);
    assert.equal(keys[start]===keys[start+1],choice==='이전 요청 재시도');
    assert.deepEqual(bodies.slice(start),['네','네']);
    assert.equal(await editor.inputValue(),'다음 답장');
  }
  console.log('PASS identical chat after re-entry waits for retry or new intent and preserves the following reply');
  const emoji = '😀'.repeat(2000);
  await editor.fill(emoji.slice(0,2000));
  assert.equal(await tab.locator('.chat-count').count(),0,'1,000 emoji stay below the warning threshold');
  await editor.fill(emoji);
  assert.equal(await tab.locator('.chat-count').innerText(),'2000 / 2000');
  assert.equal(await editor.inputValue(),emoji);
  assert.equal(await button('채팅 보내기').isEnabled(),true);
  await editor.fill(emoji + '가');
  assert.equal(await editor.inputValue(),emoji + '가');
  assert.equal(await button('채팅 보내기').isDisabled(),true);
  await tab.getByRole('alert').filter({ hasText: '2,000자' }).waitFor();
  console.log('PASS B14 supplementary characters preserved and 2,001st code point rejected');
  await tab.unroute(path,intercept);
  await editor.fill('');
  console.log('PASS drafts during slow send and failed send, retry uses original key');
}
async function checkMessageMenu(tab,width,button) {
  const leader=tab.locator('.chat-bubble').last();
  const menu=tab.getByRole('dialog',{name:'메시지 메뉴'});
  const register=button('공지로 등록');
  const shot=name=>tab.screenshot({path:resolve(output,name+'-'+width+'.png')});
  const press=(type,opts={})=>leader.dispatchEvent(type,{pointerId:5,pointerType:'touch',isPrimary:true,
    button:0,clientX:110,clientY:250,...opts});
  const touch=width<=640;
  assert.equal(await register.count(),0);
  assert.equal(await tab.locator('.chat-pin').count(),0);
  if(touch){
    await leader.tap();
    await press('pointerdown');
    await press('pointermove',{clientY:277});
    await tab.waitForTimeout(600);
    assert.equal(await menu.count(),0,'drag opens menu');
    await press('pointerdown');
    await press('pointercancel');
    await tab.waitForTimeout(600);
    assert.equal(await menu.count(),0,'canceled hold opens menu');
    await press('pointerdown');
    await menu.waitFor();
    await press('pointerup');
  }else{
    await leader.click({button:'right'});
  }
  await register.waitFor();
  await shot('notice-menu');
  const bounds=await menu.boundingBox();
  assert.ok(bounds.x>=0 && bounds.y>=0 && bounds.x+bounds.width<=width+1 &&
    bounds.y+bounds.height<=tab.viewportSize().height+1);
  if (touch) await menu.getByRole('button',{name:'취소'}).click();
  else await tab.keyboard.press('Escape');
  await menu.waitFor({state:'hidden'});
  assert.equal(await tab.getByLabel('채팅 메시지').count(),1);
  await leader.press('Shift+F10');
  await register.waitFor();
  await tab.mouse.click(3,3);
  await menu.waitFor({state:'hidden'});
  assert.equal(await tab.locator('.chat-notice').count(),0);
  const row=tab.locator('.chat-bubble').nth(-2);
  const expected=await row.locator('p').innerText();
  if(touch){
    await row.dispatchEvent('pointerdown',{pointerId:6,pointerType:'touch',isPrimary:true,button:0});
    await menu.waitFor();
    await row.dispatchEvent('pointerup',{pointerId:6,pointerType:'touch',isPrimary:true,button:0});
  }else await row.click({button:'right'});
  await register.click();
  const field=tab.getByLabel('공지 내용',{exact:true});
  await field.waitFor();
  assert.equal(await field.inputValue(),expected);
  await shot('notice-draft');
  await tab.getByRole('form',{name:'선택한 채팅으로 공지 작성'}).getByRole('button',{name:'닫기',exact:true}).click();
  await field.waitFor({state:'hidden'});
  console.log('notice menu passed',width);
}
try {
 for(const width of before?[1440,390]:[1920,1440,1366,1280,1024,820,768,720,641,640,430,390,360,320]) {
  data['/api/me'].operator=width===320;
  const height=width===320?568:width===1280?720:width<=640?844:width===1366||width===1024?768:900;
  const tab=await browser.newPage({viewport:{width,height},serviceWorkers:'block',hasTouch:width<=640});
  await tab.context().addCookies([{name:'sr_analytics_v1',value:'no',url:'https://qa.invalid'}]);
  tab.setDefaultTimeout(5000);
  const errors=[];
  const posts=[];
  tab.on('pageerror',e=>{errors.push(e.message); console.error(e.message)});
  await tab.route('**/*',route=>{
   const url=new URL(route.request().url()),path=url.pathname;
   if(url.host!=='qa.invalid')return route.abort();
   if(path==='/icons/wordmark.svg')return route.fulfill({path:resolve('frontend/dist/icons/wordmark.svg')});
   if(path.startsWith('/api/interactions/read-chat/')&&route.request().method()==='POST')
    return route.fulfill({status:204});
   if(path==='/api/ai/jobs'&&route.request().method()==='POST'){
    const request=route.request().postDataJSON();
    assert.ok(request.externalConsent && request.text==='월요일에 보자' && !request.audio);
    posts.push('assist');
    return route.fulfill({json:{status:'REVIEW',result:{fieldSuggestion:'월요일에 만나요.'}}});
   }
   if(path.endsWith('/chat')&&route.request().method()==='POST'){
    posts.push(route.request().postDataJSON().body);
    return route.fulfill({status:204});
   }
   if(path.endsWith('/chat/files')&&route.request().method()==='POST'){
    if(route.request().postDataBuffer()?.includes('filename="memo.txt"')){
     posts.push('file');
     return route.fulfill({status:204});
    }
    return route.fulfill({status:400,json:{code:'FILE_TYPE_UNSUPPORTED'}});
   }
   if(path==='/api'+meeting+'/chat/notice-source' && route.request().method()==='PUT'){
    const message=data['/api'+meeting+'/chat'].items.find(item=>item.id===route.request().postDataJSON().messageId);
    assert.ok(message);
    return route.fulfill({json:{message}});
   }
   if(route.request().isNavigationRequest()||path.startsWith('/assets/'))return route.fulfill({path:resolve('frontend/dist',path.startsWith('/assets/')?path.slice(1):'index.html')});
   if(path.endsWith('/events'))return route.fulfill({contentType:'text/event-stream',body:'event: ready\ndata: {}\n\n'});
   return route.fulfill({status:data[path]?200:404,json:data[path]??{}});
  });
  const go=path=>tab.goto('https://qa.invalid'+path);
  const button=name=>tab.getByRole('button',{name,exact:true});
  const viewport=()=>tab.locator('meta[name="viewport"]').getAttribute('content');
  const aligned=async selector=>{
   await tab.locator(selector).first().waitFor();
   const bounds=await tab.locator(selector).evaluateAll(nodes=>nodes.filter(n=>n.offsetWidth).map(n=>n.getBoundingClientRect()));
   assert.ok(bounds.length>1,selector+' is missing');
   for(const box of bounds.slice(1)) {
    assert.ok(Math.abs(box.width-bounds[0].width)<2,selector+' widths at '+width);
    if(Math.abs(box.top-bounds[0].top)<2)assert.ok(Math.abs(box.height-bounds[0].height)<2,selector+' heights at '+width);
   }
  };
  const snap=async name=>{
   const box=tab.locator(before?'[aria-label="회차 채팅"]':'.chat-thread');
   await box.locator('.chat-feed > li').last().waitFor().catch(async e=>{console.error((await tab.locator('body').innerText()).slice(0,800));throw e});
   const bounds=await box.boundingBox();
   const {x,y,width:w,height:h}=bounds;
   console.log(name,width,'chat',...[x,y,w,h].map(Math.round));
   if(before)await box.scrollIntoViewIfNeeded();
   else {
    assert.ok(x>=-1 && y>=-1 && x+w<=width+1 && y+h<=height+1,name+' fits '+JSON.stringify(bounds));
    assert.ok(width<=640 || (name==='friend' && width>=768 ? w<=Math.max(420,width*.53) : w<=400));
    const metrics=await tab.evaluate(()=>{
     const feed=document.querySelector('.chat-feed'),input=document.querySelector('.chat-thread textarea'),mic=document.querySelector('.chat-mic');
     const nav=[...document.querySelectorAll('.workspace-nav a')].map(a=>a.getBoundingClientRect());
     return {overflow:document.documentElement.scrollWidth-innerWidth, feedOverflow:feed.scrollWidth-feed.clientWidth,
      end:feed.scrollHeight-feed.clientHeight-feed.scrollTop,controls:Math.abs(input.offsetHeight-mic.offsetHeight),
      nav:Math.max(...nav.map(r=>r.height))-Math.min(...nav.map(r=>r.height)),
      widths:Math.max(...nav.map(r=>r.width))-Math.min(...nav.map(r=>r.width))};
    });
    for(const [key,v] of Object.entries(metrics))assert.ok(v<=2, name+' '+width+' '+key+' '+v);
    await checkAction(tab,false);
    if(width>=1024 && name!=='friend') {
     const card=await tab.locator(name==='team'?'.board':'.meeting-hero').first().boundingBox();
     assert.ok(card.x+card.width<=x-10, name+' obscured by dock at '+width);
    }
   }
   await tab.screenshot({path:resolve(output,name+'-'+width+'.png')});
   if(!before && [1440,390].includes(width))await checkSending(tab,name,width);
  };
  await go(meeting);
  const baseViewport=await viewport();
  if(before){
   if(width<=640)await tab.locator('.mobile-views select').selectOption({label:'채팅'});
   await snap('before');
  }else{
   if(width<=640)await aligned('.view-choices > *');
   else await aligned('.meeting-home-grid:has(> .meeting-hero) > section');
   await aligned('.schedule-actions > *');
   if(width===320||width===390)await tab.screenshot({path:resolve(output,'meeting-home-'+width+'.png')});
   await button('통화 채팅').click();
   await snap('call');
   if([1440,390,320].includes(width)){
    await button('받아쓰기 · AI').click();
    const review=tab.getByRole('dialog',{name:'받아쓰기와 AI 입력'});
    await review.waitFor();
    await tab.screenshot({path:resolve(output,'dictation-'+width+'.png')});
    await tab.keyboard.press('Escape');
    await review.waitFor({state:'hidden'});
    await checkAction(tab,false);
   }
   assert.equal(await button('마크다운 미리보기').count(),0);
   await button('첨부 및 도구').click();
   await aligned('.chat-file-types button');
   const tray=tab.getByRole('group',{name:'첨부 및 도구'});
   await tray.getByText('회차 파일 주고받기',{exact:true}).waitFor();
   assert.ok(await tab.locator('.chat-editor').evaluate(el=>el.scrollWidth<=el.clientWidth+1));
   if([1440,390,320].includes(width))await tab.screenshot({path:resolve(output,'tools-'+width+'.png')});
   await tab.keyboard.press('Escape');
   await tray.waitFor({state:'hidden'});
   assert.equal(await button('첨부 및 도구').getAttribute('aria-expanded'),'false');
   assert.ok(await button('첨부 및 도구').evaluate(el=>el===document.activeElement));
   if([1440,390,320].includes(width))await checkMessageMenu(tab,width,button);
   const chatViewport=width<=640?baseViewport+', interactive-widget=resizes-content':baseViewport;
   assert.equal(await viewport(),chatViewport);
   await button('채팅 닫기').click();
   assert.equal(await viewport(),baseViewport);
   await go(team);
   await tab.locator('.meeting-overview .meeting-hero').waitFor({state:'attached'});
   if(width<=640)await aligned('.view-choices > *');
   else {
    await tab.locator('.board-tabs button').first().waitFor();
    await aligned('.board-tabs > *');
    await aligned('.board-toolbar .choice-bar > button');
    assert.equal(await tab.locator('.board-toolbar .choice-bar > button').count(),4);
    await aligned('.meeting-home-grid:has(> .meeting-hero) > section');
   }
   if(width===1440||width===390)await tab.screenshot({path:resolve(output,'team-home-'+width+'.png')});
   await button('팀 채팅').click();
   await snap('team');
   assert.equal(await tab.locator('.chat-actionable').count(),0);
   assert.equal(await viewport(),chatViewport);
   if(width===1440||width===390){
    const list=tab.locator('.chat-feed');
    const key='/api'+team+'/chat';
    const original=data[key];
    // Check scrolling on delivery, independent of the idle polling backoff.
    const deliver=async count=>{
     data[key]=history('team',count);
     await tab.evaluate(()=>navigator.serviceWorker.dispatchEvent(new MessageEvent('message',{data:'inbox-changed'})));
    };
    await deliver(24);
    await list.locator('.chat-line').nth(23).waitFor();
    await list.evaluate(el=>{el.scrollTop=0});
    await deliver(25);
    await button('새 메시지 ↓').click();
    assert.ok(await list.evaluate(el=>el.scrollHeight-el.clientHeight-el.scrollTop<2));
    data[key]=original;
   }
   await button('채팅 닫기').click();
   assert.equal(await viewport(),baseViewport);
   await go('/friends');
   await button('친구 추가').click();
   await button('초대 링크와 QR 만들기').click();
   await tab.locator('.friend-add svg').waitFor();
   assert.ok(await button('링크 복사').isVisible());
   assert.ok(!(await tab.locator('.friend-add').innerText()).includes(me));
   if(width===320||width===1440)await tab.screenshot({path:resolve(output,'add-'+width+'.png')});
   await button('닫기').click();
   await tab.getByText('저녁 스터디',{exact:true}).waitFor();
   const contact=button('민서 님과 채팅 · 내 메모 저녁 스터디');
   assert.equal(await contact.locator('.mobile-icon').isVisible(),width<768);
   assert.ok(await contact.evaluate(node=>node.scrollWidth<=node.clientWidth));
   await contact.click();
   await snap('friend');
   if([1440,390,320].includes(width))await checkComposer(tab,width,button,posts);
   if(width===390){
    await checkRotationAndRetry(tab,button);
    await button('첨부 및 도구').click();
    assert.equal(await button('회차 파일 주고받기').count(),0);
    const pick=tab.waitForEvent('filechooser');
    await button('파일').click();
    await (await pick).setFiles({name:'취소.txt',mimeType:'text/plain',buffer:Buffer.from('취소')});
    await checkAction(tab,true);
    await button('첨부 취소').click();
    await checkAction(tab,false);
    await button('첨부 및 도구').click();
    const bad=tab.waitForEvent('filechooser');
    await button('사진').click();
    await (await bad).setFiles({name:'크기초과.jpg',mimeType:'image/jpeg',buffer:Buffer.alloc(10485761)});
    await tab.getByText(/10 MiB 이하의 파일/).waitFor();
    await checkAction(tab,false);
    await tab.getByLabel('채팅 메시지').fill('첨부 없이 보낼게요.');
    await button('채팅 보내기').click();
    await checkAction(tab,false);
    assert.equal(posts.at(-1),'첨부 없이 보낼게요.');
    assert.equal(await tab.locator('.chat-file-error').count(),0,'clear the stale file error after a plain reply');
    await tab.getByLabel('채팅 메시지').fill('작성 중인 메시지');
    await button('첨부 및 도구').click();
    const invalid=tab.waitForEvent('filechooser');
    await button('사진').click();
    await (await invalid).setFiles({name:'형식오류.jpg',mimeType:'image/jpeg',buffer:Buffer.from('text')});
    await button('채팅 보내기').click();
    await tab.getByText(/파일 형식이나 내용이 올바르지/).waitFor();
    await button('첨부 취소').click();
    assert.equal(await tab.getByLabel('채팅 메시지').inputValue(),'작성 중인 메시지');
    await checkAction(tab,true);
    assert.equal(await tab.locator('.chat-error').count(),0);
   }
   assert.equal(await tab.locator('.chat-actionable').count(),0);
   assert.equal(await viewport(),chatViewport);
   const editor=tab.getByLabel('채팅 메시지');
   await editor.fill('한글 조합 중');
   await checkAction(tab,true);
   await editor.dispatchEvent('keydown',{key:'Enter',isComposing:true});
   assert.equal(await editor.inputValue(),'한글 조합 중');
   if(width===320||width===1440) {
    await button('첨부 및 도구').click();
    const pick=tab.waitForEvent('filechooser');
    await button('파일').click();
    await (await pick).setFiles({name:'긴파일명'.repeat(30)+'.txt',mimeType:'text/plain',buffer:Buffer.from('취소')});
    await tab.getByLabel('채팅 메시지').fill('긴메시지'.repeat(500));
    await button('첨부 및 도구').click();
    await button('마크다운 미리보기').click();
    assert.ok(await tab.locator('.chat-compose').evaluate(el=>el.scrollWidth<=el.clientWidth && el.getBoundingClientRect().bottom<=innerHeight));
    await button('첨부 및 도구').click();
    if(width===320) {
     await tab.setViewportSize({width,height:380});
     await tab.waitForFunction(()=>document.querySelector('.chat-dock').clientHeight<=380);
     assert.ok(await tab.locator('.chat-feed').evaluate(el=>el.getBoundingClientRect().bottom<=document.querySelector('.chat-compose').getBoundingClientRect().top+1));
     await tab.screenshot({path:resolve(output,'compact-tools.png')});
    }
    assert.ok(await tab.locator('.chat-compose').evaluate(el=>el.scrollWidth<=el.clientWidth && el.getBoundingClientRect().bottom<=innerHeight));
    assert.ok(await button('채팅 보내기').evaluate(el=>el.getBoundingClientRect().bottom<=innerHeight));
    await button('미리보기 닫기').click();
    if(width===320)await tab.setViewportSize({width,height});
    await button('첨부 취소').click();
   }
   if(width>=768) {
    const panels=await tab.locator('.friend-list,.friend-conversation').evaluateAll(els=>els.map(e=>e.getBoundingClientRect().height));
    assert.equal(panels.length,2);
    assert.ok(Math.abs(panels[0]-panels[1])<2);
   }
   await tab.getByLabel('채팅 메시지').fill('다른 친구에게 보이면 안 되는 초안');
   if(width<768)await button('채팅 닫기').click();
   await tab.locator('.friend-contact').nth(1).click();
   await tab.getByText('첫 메시지를 남겨 보세요.').waitFor();
   assert.equal(await tab.getByLabel('채팅 메시지').inputValue(),'');
   assert.equal(await tab.locator('.chat-line').count(),0);
  }
  assert.deepEqual(errors,[]);
  await tab.close();
 }
}finally{await browser.close()}
