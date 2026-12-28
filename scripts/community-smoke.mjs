// node scripts/community-smoke.mjs <playwright-core/index.mjs> <output> [--webkit] [--dist frontend/dist]
import assert from 'node:assert/strict';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const apple = process.argv.includes('--webkit');
const out = resolve(process.argv[3], apple ? 'webkit' : 'chrome');
const option = key => process.argv.includes(key) ? process.argv[process.argv.indexOf(key) + 1] : null;
const dist = resolve(option('--dist') || 'frontend/dist');
mkdirSync(out, {recursive:true});
const origin = 'https://qa.invalid';
const date = '2026-12-28';
const id = n => '00000000-1000-4000-8111-' + String(n).padStart(12,'0');
const account = {id:id(1), displayName:'지우', today:date, timeZone:'Asia/Seoul'};
const team = {id:id(2), name:'알고리즘 함께 풀기', role:'LEADER'};
const post = (n, kind, topic, slot, rhythm, style) => ({id:id(n), kind, topic, slot, rhythm, style,
  expiresAt: '2027-01-0' + (5 - (n % 5)) + 'T02:00:00Z'});

async function fixture(page) {
  const cards = [
    post(10,'FRIEND','CODING','MORNING','WEEKDAY','FOCUS'),
    post(11,'TEAM','LANGUAGE','EVENING','DAILY','QUESTION'),
    post(12,'TEAM','READING','AFTERNOON','WEEKEND','REVIEW'),
    post(13,'FRIEND','EXAM','FLEXIBLE','WEEKLY','CHECKIN'),
  ];
  const state = { requests:[], seen:[], cards, mine:[], sent:[], received:[], blocks:[], errors:[], fail:false, joined:false };
  await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
  await page.routeWebSocket('**/*', socket => socket.close());
  page.on('pageerror', error => state.errors.push(error.message));
  await page.route('**/*', async route => {
    const req=route.request(), url=new URL(req.url()), path=url.pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    try {
      if(url.origin !== origin) return route.abort();
      if(req.isNavigationRequest() || path.startsWith('/assets/') || path.startsWith('/icons/')){
        const file=resolve(dist,req.isNavigationRequest()?'index.html':path.slice(1));
        assert.ok(file.startsWith(dist+sep));
        return route.fulfill({path:file});
      }
      if(path==='/api/me') return send(account);
      if(path==='/api/csrf') return send({token:'qa',viewer:account.id,headerName:'X-CSRF-TOKEN'});
      if(path==='/api/inbox/unread-count')return send({viewer:account.id,notices:0,interactions:3});
      if(path==='/api/teams')return send({items:[team]});
      if(path==='/api/friends'||path==='/api/friends/entry')return send({account,viewer:account.id,
        items:[{displayName:'민서',id:id(5),status:'FRIEND',note:null,unreadMessages:3,unreadThrough:id(8)}]});
      if(path.endsWith('/chat') && state.chatGate) {
        assert.equal(req.method(),'GET');
        await state.chatGate;
        return send({viewer:account.id,nextCursor:null,items:[
          {id:id(8),sequence:8,mine:false,name:'민서',body:'늦게 도착한 메시지',createdAt:date+'T10:00:00Z'},
        ]});
      }
      if(path.includes('/read-chat/') && state.chatGate) {
        assert.equal(req.method(),'POST');
        assert.equal(path.split('/').at(-1),id(8));
        state.receipts++;
        return route.fulfill({status:204,headers:{'X-Inbox-Viewer':account.id,'X-Inbox-Count':'0'}});
      }
      if(path.endsWith('/chat')||path.includes('/read-chat/')) throw new Error('Unexpected read or message');
      if(!path.startsWith('/api/community'))return send({items:[]});
      assert.equal(req.headers()['x-expected-account'],account.id);
      if(req.method()==='GET') {
        state.seen.push(url.search);
        if(state.fail)return send({},503);
        return send({
          posts:state.cards.filter(card=>['kind','topic','slot'].every(k=>!url.searchParams.has(k)||card[k]===url.searchParams.get(k))),
          teams:[team],mine:state.mine,received:state.received,sent:state.sent,blocks:state.blocks,more:false,
        });
      }
      assert.equal(req.method(),'POST');
      assert.equal(req.headers()['x-csrf-token'],'qa');
      assert.ok(req.headers()['idempotency-key']);
      const body=req.postDataJSON();
      state.requests.push({path,body});
      if(path==='/api/community/posts') {
        assert.equal(body.agree,true);
        if(body.kind==='TEAM')assert.equal(body.teamId,team.id);
        const item={post:{...body,id:id(30),expiresAt:'2027-01-04T02:00:00Z'},teamName:body.teamId?team.name:null};
        state.mine.push(item);
        state.received.push({id:id(31),post:item.post,displayName:'하늘',intent:'ROUTINE',status:'PENDING'});
      } else if(path.startsWith('/api/community/posts/')){
        const current=path.split('/').at(-1);
        const card=state.cards.find(c=>c.id===current);
        if(body.action==='APPLY'){
          assert.equal(body.agree,true);
          assert.ok(card);
          state.sent.push({id:id(40),post:card,displayName:null,teamName:null,intent:body.intent,status:'PENDING'});
        } else if(body.action==='BLOCK')state.blocks.push({id:id(60),createdAt:date+'T08:00:00Z'});
        else if(body.action==='CLOSE'){state.mine=[];state.received=[];}
        else assert.equal(body.action,'FLAG');
        state.cards=state.cards.filter(c=>c.id!==current);
      } else if(path.endsWith('/remove'))state.blocks=[];
      else if(path.endsWith(id(31))){
        if(body.action==='APPROVE'){
          assert.equal(body.agree,true);
          state.received[0].status='APPROVED';
        } else {assert.equal(body.action,'DECLINE');state.received=[];}
      } else {
        assert.equal(body.action,'JOIN');
        assert.equal(state.sent[0].status,'APPROVED');
        assert.equal(body.agree,true);
        state.sent[0].status='JOINED';state.joined=true;
        return send({destination:id(52)});
      }
      return send({destination:null});
    }catch(error){state.errors.push(path+' '+error.message);return send({},500);}
  });
  return state;
}

async function run(browser,width) {
  const mobile = width<600;
  const page=await browser.newPage({viewport:{width,height:width===320?640:844}, locale:'ko-KR',
    deviceScaleFactor:width===390?2:1, timezoneId:'Asia/Seoul', isMobile:mobile, hasTouch:mobile, serviceWorkers:'block'});
  page.setDefaultTimeout(12000);
  const state=await fixture(page);
  const click=locator=>mobile?locator.tap():locator.click();
  const dialog=page.locator('.community-dialog[open]');
  const button=(name,root=dialog)=>root.getByRole('button',{name,exact:typeof name==='string'});
  const press=(name,root)=>click(button(name,root));
  const filename=tag=>resolve(out,width+'-'+tag+'.png');
  const checks=[];
  const capture=async tag=>{
    await page.evaluate(()=>document.fonts.ready);
    const problems=await page.evaluate(()=>{
      const errors=[];
      if(document.documentElement.scrollWidth>innerWidth+1)errors.push('viewport');
      for(const item of document.querySelectorAll('.community-entry,.community-dialog[open],.cb-content,.cb-card,.cb .cb-field,.cb button,.cb select,.cb h3')) {
        const rect=item.getBoundingClientRect();
        if(!rect.height)continue;
        if(rect.left < -1 || rect.right > innerWidth+1 || item.scrollWidth>item.clientWidth+1)
          errors.push(item.className || item.tagName);
        if(item.matches('button,select') && (rect.height < 43 || rect.width < 43))errors.push('small '+item.innerText);
      }
      return errors;
    });
    await page.screenshot({path:filename(tag)});
    assert.deepEqual(problems,[],tag+' geometry');
    checks.push(tag);
  };
  try {
    await page.goto(origin+'/friends');
    const entry=page.locator('.community-entry');
    await entry.waitFor();
    await capture('friends');
    assert.ok(await entry.locator('.mobile-icon').isVisible());
    assert.deepEqual(state.seen,[]);
    await click(entry);
    await dialog.locator('.cb-card').first().waitFor();
    await capture('feed');
    assert.ok(await button('게시판 새로고침').locator('.mobile-icon').isVisible());
    assert.equal(await dialog.locator('.cb-card').count(),4);
    await dialog.getByRole('combobox',{name:'주제'}).selectOption('CODING');
    await dialog.getByRole('combobox',{name:'시간대'}).selectOption('MORNING');
    await page.waitForFunction(()=>document.querySelectorAll('.cb-card').length===1);
    await press('신청하기');
    await button('동의하고 신청 보내기').waitFor();
    await capture('apply');
    assert.equal(state.requests.length,0);
    await press('동의하고 신청 보내기');
    await button('신청 관리').waitFor();
    assert.equal(state.joined,false);
    Object.assign(state.sent[0],{displayName:'민준',status:'APPROVED'});
    await press('게시판 새로고침');
    await press('참여 확인');
    await button('친구 맺기').waitFor();
    await capture('join');
    await press('친구 맺기');
    await dialog.getByRole('link',{name:/친구 채팅 열기/}).waitFor();
    assert.equal(state.joined,true);
    await press('모집글 쓰기');
    await press('스터디 팀');
    await dialog.getByRole('combobox',{name:'모집할 팀'}).selectOption(team.id);
    await dialog.getByRole('combobox',{name:'주제'}).selectOption('LANGUAGE');
    await capture('write');
    await press('동의하고 7일간 게시');
    await button('신청 검토').waitFor();
    await capture('mine');
    await press('신청 검토');
    await press('동의하고 승인');
    await press('승인 관리');
    await press('승인 취소');
    await press('모집 마감');
    await press('마감 확인');
    await dialog.getByText('모집을 마감했어요.').waitFor();
    await press('모집 찾기');
    await press('전체 보기');
    await click(button('숨김·차단·신고').first());
    await press('커뮤니티에서 차단');
    await press('차단 확인');
    await click(dialog.locator('summary'));
    await press('차단 해제');
    await press('차단 해제 확인');
    await dialog.getByText('차단을 해제했어요.').waitFor();
    await press('모집 찾기');
    await click(button('숨김·차단·신고').first());
    await button('신고하고 숨기기').waitFor();
    await capture('safety');
    await press('신고하고 숨기기');
    await dialog.getByText(/아직 운영자 검토 전/).waitFor();
    await page.waitForFunction(()=>document.querySelectorAll('.cb-card').length===1);
    state.fail=true;
    await press('게시판 새로고침');
    await button('다시 시도').waitFor();
    assert.equal(await dialog.locator('.cb-card').count(),0);
    state.fail=false;
    await press('다시 시도');
    await button('신청하기').waitFor();
    await press('게시판 닫기');
    assert.equal(await page.locator('.new-messages').first().textContent(),'3');
    if(!mobile){
      // Complete a pending history request behind the board. The message is only
      // seen after the dialog closes, even if the chat stays mounted underneath.
      state.receipts=0;
      let release;
      state.chatGate=new Promise(done=>{release=done;});
      await click(page.locator('.friend-contact').first());
      const editor=page.locator('.friend-conversation textarea[aria-label="채팅 메시지"]');
      await editor.fill('내일 함께 공부할까?');
      await click(entry);
      await dialog.locator('.cb-card').first().waitFor();
      release();
      await page.getByText('늦게 도착한 메시지').waitFor({state:'attached'});
      await page.waitForTimeout(6300); // Let the actual 6-second receipt delay elapse.
      assert.equal(state.receipts,0);
      await press('게시판 닫기');
      assert.equal(await editor.inputValue(),'내일 함께 공부할까?');
      await page.getByText('늦게 도착한 메시지').waitFor({state:'visible'});
      const deadline=Date.now()+10000;
      while(!state.receipts && Date.now()<deadline)await page.waitForTimeout(120);
      assert.equal(state.receipts,1);
      checks.push('chat-draft-preserved-and-read-only-after-board-closed');
    }
    await page.goto(origin+'/teams');
    await click(entry);
    await button('스터디 팀').waitFor();
    assert.equal(await button('스터디 팀').getAttribute('aria-pressed'),'true');
    await press('게시판 닫기');
    assert.deepEqual(state.errors,[]);
    return {width,checks,actions:state.requests.map(r=>r.body.action||'POST'),success:true};
  } catch(error) {
    console.error(error.message,JSON.stringify(state.errors),page.url(),(await page.locator('body').innerText()).slice(-650));
    await page.screenshot({path:filename('failure')});
    throw error;
  } finally { await page.close(); }
}
const browser=await (apple?webkit:chromium).launch(apple?{}:{channel:'chrome'});
try {
  const results=[];
  const widths=option('--width')?[Number(option('--width'))]:[390,320,1280];
  for(const width of widths)results.push(await run(browser,width));
  writeFileSync(resolve(out,'checks.json'),JSON.stringify(results,null,2));
  console.log(JSON.stringify(results));
} finally {await browser.close();}
