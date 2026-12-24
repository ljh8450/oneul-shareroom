// node scripts/friend-cheer-smoke.mjs <playwright-core/index.mjs> <output> [--webkit]
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
mkdirSync(out, {recursive:true});
const dist = resolve('frontend/dist');
const apple = process.argv.includes('--webkit');
const origin = 'https://qa.invalid';
const browser = apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
const errors = [];
try {
  for (const width of apple ? [390] : [320,390,768,1366]) {
    const page = await browser.newPage({ viewport:{width,height:844}, locale:'ko-KR', serviceWorkers:'block',
      isMobile:width<640, hasTouch:width<640 });
    const posts = [], saved = new Map(), reads = [];
    const friend = '00000000-0000-4000-8000-000000000001';
    const path = '/api/friends/'+friend+'/cheers';
    const chat = '/api/friends/'+friend+'/chat';
    const items = [];
    let me = 'sender', failRead = true;
    let status = 503;
    let people = ['지우','하늘','매일 아침 공부하는 친구','민지'].map((displayName,i) => ({
      displayName,id:friend.slice(0,-1)+(i+1),status:i===3?'RECEIVED':'FRIEND',note:i===0?'월요일 독서 모임':null,
    }));
    page.setDefaultTimeout(6500);
    page.on('pageerror',error=>errors.push(error.message));
    await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
    await page.route('**/*', route => {
      const req=route.request(), url=new URL(req.url()), p=url.pathname;
      const json=body=>route.fulfill({json:body});
      if (url.origin!==origin) return route.abort();
      if(req.isNavigationRequest() || p.startsWith('/assets/') || p.startsWith('/icons/'))
        return route.fulfill({path:resolve(dist,req.isNavigationRequest()?'index.html':p.slice(1))});
      if(p==='/api/me') return json({id:me,displayName:me==='sender'?'다온':'지우',today:'2026-12-24',timeZone:'Asia/Seoul'});
      if(p==='/api/inbox/unread-count') return json({viewer:me,notices:0,interactions:items.filter(i=>i.unread).length});
      if(p==='/api/csrf') return json({token:'qa',headerName:'X-CSRF-TOKEN'});
      if(p==='/api/friends') return json({viewer:me,items:people});
      if(p==='/api/notices') return json({items:[],unreadCount:0,nextCursor:null});
      if(p==='/api/interactions') return json({viewer:me,items});
      if(req.method()==='POST' && p.startsWith('/api/interactions/')) {
        reads.push(p);
        const item=items.find(i=>p==='/api/interactions/'+i.id+'/read/'+i.eventId);
        if(!item) return route.fulfill({status:404});
        if(failRead) {
          failRead=false;
          return route.fulfill({status:503,json:{code:'SERVER_ERROR'}});
        }
        item.unread=false;
        return route.fulfill({status:204});
      }
      if(req.method()==='POST') {
        const key=req.headers()['idempotency-key'], body=req.postDataJSON();
        posts.push({key,body,p});
        if(p!==path) return route.fulfill({status:404});
        if(status===404) people=people.slice(1);
        else saved.set(key,body.phrase); // Server committed but the first response was lost.
        return route.fulfill({status});
      }
      if(p===chat) return json({viewer:me,items:[],nextCursor:null});
      return route.fulfill({status:404});
    });
    const button=name=>page.getByRole('button',{name,exact:true});
    const open=button('지우 님에게 응원');
    const modal=page.locator('.friend-cheer-dialog');
    const shot=async name=>{
      await page.mouse.move(0,0);
      await page.screenshot({path:resolve(out,name+'-'+width+'.png'),animations:'disabled'});
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth &&
        [...document.querySelectorAll('.friend-row,.friend-list,dialog[open],.notice-row')].every(el=>el.scrollWidth<=el.clientWidth)));
    };
    await page.goto(origin+'/friends');
    await open.waitFor();
    assert.equal(await page.locator('.friend-cheer').count(),3,'no cheer for pending requests');
    assert.ok((await open.boundingBox()).height>=44);
    await shot('friends');
    await open.click();
    await modal.getByText(/친구의 알림함에 도착해요.*푸시도 가요.*채팅에는 남지 않아요/).waitFor();
    await button('달성을 축하해요').click();
    assert.equal(await button('달성을 축하해요').getAttribute('aria-pressed'),'true');
    await shot('choose');
    await page.keyboard.press('Escape');
    await modal.waitFor({state:'hidden'});
    assert.deepEqual(posts,[]);
    const draft=page.getByLabel('채팅 메시지',{exact:true});
    if(width>=768) {
      await page.locator('.friend-contact').first().click();
      await page.getByText('첫 메시지를 남겨 보세요.').waitFor();
      await draft.fill('응원과 별도로 작성 중인 글');
    }
    await open.click();
    await button('달성을 축하해요').click();
    await button('응원 보내기').press('Enter');
    await modal.getByRole('alert').waitFor();
    await shot('retry');
    status=204;
    await button('다시 보내기').click();
    await page.getByText('지우 님에게 응원을 보냈어요.').waitFor();
    assert.equal(await open.getAttribute('data-sent'),'true');
    assert.ok(posts[0].key);
    assert.deepEqual(posts,[0,1].map(()=>({p:path,key:posts[0].key,body:{phrase:'CONGRATS'}})));
    await shot('sent');
    if(width>=768) assert.equal(await draft.inputValue(),'응원과 별도로 작성 중인 글');
    else await page.locator('.friend-contact').first().click();
    await page.locator('.chat-feed').getByText('첫 메시지를 남겨 보세요.').waitFor();
    assert.equal(await page.locator('.chat-line').count(),0);
    await button('채팅 닫기').click();
    await open.click();
    await button('응원 보내기').click();
    await modal.waitFor({state:'hidden'});
    assert.deepEqual(posts[2].body,{phrase:'CHEER'});
    assert.ok(posts[2].key && posts[2].key!==posts[0].key);
    assert.deepEqual(Array.from(saved.values()),['CONGRATS','CHEER']);
    status=404;
    await open.click();
    await button('응원 보내기').click();
    await page.getByText('더 이상 이 친구에게 응원을 보낼 수 없어요.').waitFor();
    await open.waitFor({state:'hidden'});
    assert.equal(posts.length,4);
    assert.equal(posts[3].p,path);
    assert.equal(saved.size,2);

    // Reopen as the recipient. Chat and both cheer phrases have separate read states.
    me='recipient';
    for(const [i,cheer] of [...saved.values(),null].entries()) {
      items.push({id:'notice'+i,eventId:'event'+i,kind:'FRIEND',scopeId:friend,teamId:null,label:'다온',
        happenedAt:'2026-12-24T00:0'+i+':00Z',unread:true,...(cheer && {cheer})});
    }
    await page.goto(origin+'/inbox');
    const count=n=>page.locator('.inbox-panel').getByText('읽지 않은 알림 '+n+'건',{exact:true});
    await count(3).waitFor();
    const cheers=page.locator('.notice-row.friend-cheer-notice');
    assert.equal(await cheers.count(),2);
    assert.equal(await button('친구 채팅 열기').count(),1);
    const mark=row=>row.getByRole('button',{name:'응원 읽음 처리',exact:true});
    for(const phrase of ['달성을 축하해요','응원해요']) {
      const row=cheers.filter({hasText:phrase});
      assert.match(await row.innerText(),/다온/);
      assert.equal(await row.locator('a').count(),0);
      await row.locator('svg').first().waitFor();
      await mark(row).waitFor();
    }
    await shot('delivered');
    const congrats=cheers.filter({hasText:'달성을 축하해요'});
    await mark(congrats).click();
    await page.locator('.inbox-panel').getByRole('alert').waitFor();
    await count(3).waitFor();
    assert.equal(page.url(),origin+'/inbox');
    await mark(congrats).click();
    await count(2).waitFor();
    assert.deepEqual(reads,Array(2).fill('/api/interactions/notice0/read/event0'));
    assert.equal(page.url(),origin+'/inbox');
    assert.match(await congrats.innerText(),/읽음/);
    assert.equal(await congrats.getByRole('button').count(),0);
    await shot('read');
    await button('안 읽음').click();
    await congrats.waitFor({state:'hidden'});
    await mark(cheers.filter({hasText:'응원해요'})).waitFor();
    await button('친구 채팅 열기').waitFor();
    await button('읽음').click();
    await congrats.waitFor();
    assert.equal(await cheers.count(),1);
    assert.deepEqual(items.map(i=>i.unread),[false,true,true]);
    assert.equal(posts.length,4);
    await page.close();
    console.log('PASS',width,'eligibility, choices, retry key, lost access, no chat, separate inbox rows, read retry, filters, overflow');
  }
  assert.deepEqual(errors,[]);
} finally {
  await browser.close();
}
