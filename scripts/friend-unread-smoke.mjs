// node scripts/friend-unread-smoke.mjs <playwright-core/index.mjs> <output> [--webkit]
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const {chromium,webkit} = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]), dist = resolve('frontend/dist');
mkdirSync(out,{recursive:true});
const apple = process.argv.includes('--webkit');
const browser = apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
const base = 'https://qa.invalid';
const id = i => '11111111-1111-4111-8111-'+String(i).padStart(12,'0');
const account = {id:id(1),displayName:'지우',timeZone:'Asia/Seoul',today:'2026-12-26'};
try {
  for(const width of apple ? [390] : [390,320,768,1366]){
    const mobile = width < 768;
    const page = await browser.newPage({viewport:{width,height:844},deviceScaleFactor:width===390?2:1,
      isMobile:mobile,hasTouch:mobile,serviceWorkers:'block',locale:'ko-KR',timezoneId:'Asia/Seoul'});
    const errors = [];
    page.setDefaultTimeout(8000);
    page.on('pageerror',error=>errors.push(error.message));
    const contacts = [['민서','저녁 스터디'],['준호',null],['하늘','독서 모임'],['유진',null],['지호','주말 러닝'],['다은',null]]
      .map(([displayName,note],i)=>({id:id(i+2),displayName,note,status:'FRIEND',
        unreadMessages:i===0?3:i===3?1:0,unreadThrough:i===0?id(103):i===3?id(201):null}));
    const writes=[], messages=[];
    let lists=0, failure=false, release;
    const responseGate = new Promise(done=>{release=done;});
    const latest = n => ({id:id(n),sequence:n,mine:false,name:'민서',body:'질문 '+n,createdAt:'2026-12-26T00:00:00Z'});
    messages.push(latest(103),latest(102),latest(101));
    await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:base}]);
    await page.routeWebSocket('**/*',socket=>socket.close());
    await page.route('**/*',async route=>{
      const req=route.request(),url=new URL(req.url()),path=url.pathname;
      const json=data=>route.fulfill({json:data});
      if(url.origin!==base) return route.abort();
      if(req.isNavigationRequest() || /^\/(assets|icons)\//.test(path)){
        const file=resolve(dist,req.isNavigationRequest()?'index.html':path.slice(1));
        assert.ok(file.startsWith(dist+sep));
        return route.fulfill({path:file});
      }
      if(path==='/api/me') return json(account);
      if(path==='/api/friends'||path==='/api/friends/entry'){
        lists++;
        return json({account,viewer:account.id,items:contacts});
      }
      if(path==='/api/csrf') return json({token:'qa',headerName:'X-CSRF-TOKEN',viewer:account.id});
      if(path==='/api/inbox/unread-count') return json({viewer:account.id,notices:0,interactions:2});
      if(path==='/api/friends/'+id(2)+'/chat') return json({viewer:account.id,items:messages,nextCursor:null});
      if(path.startsWith('/api/interactions/read-chat/')){
        assert.equal(req.method(),'POST');
        assert.equal(req.headers()['x-expected-account'],account.id);
        writes.push(path.split('/').at(-1));
        if(failure) return route.fulfill({status:503,json:{}});
        if(writes.length===2) await responseGate;
        return route.fulfill({status:204,headers:{'X-Inbox-Viewer':account.id,'X-Inbox-Count':'1'}});
      }
      return route.fulfill({status:404,json:{}});
    });
    const first=page.locator('.friend-contact').first();
    const badge=first.locator('.new-messages');
    const total=page.locator('.friend-list header small b');
    const reload=page.locator('.friend-list header button');
    const expectCount=async (node,value)=>node.getByText(String(value),{exact:true}).waitFor();
    await page.goto(base+'/friends');
    await page.locator('.friend-contact').last().waitFor();
    await page.locator('.inbox-badge').waitFor();
    await page.evaluate(()=>document.fonts.ready);
    assert.equal(await total.innerText(),'4');
    assert.equal(await badge.innerText(),'3');
    assert.equal(await first.getAttribute('aria-describedby'),await badge.getAttribute('id'));
    assert.equal(await page.locator('.friend-row .new-messages').count(),2);
    assert.equal(await page.locator('.inbox-badge').innerText(),'2');
    const fits=()=>page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth &&
      [...document.querySelectorAll('.friend-list,.friend-name,.friend-contact,.new-messages')].every(e=>e.scrollWidth<=e.clientWidth+1));
    assert.ok(await fits(),'wide friend list at '+width);
    await page.screenshot({path:resolve(out,'chat-'+width+'.png')});
    assert.equal(writes.length,0);
    if(width===390){
      const open=async()=>{
        await first.click();
        await page.getByText('질문 '+messages[0].sequence,{exact:true}).waitFor();
        await page.waitForTimeout(250);
      };
      const close=async()=>{
        const sending=page.waitForRequest(req=>req.url().includes('/read-chat/'));
        await page.getByRole('button',{name:'채팅 닫기'}).click();
        await sending;
      };
      // A failed acknowledgement must retain the count and permit a retry on reopening.
      failure=true;
      await open();
      await close();
      await first.waitFor();
      assert.equal(await badge.innerText(),'3');
      failure=false;
      await open();
      await close();
      contacts[0].unreadMessages=1;
      contacts[0].unreadThrough=id(104);
      messages.unshift(latest(104));
      await reload.click();
      await expectCount(first,1);
      release();
      await page.waitForTimeout(200);
      assert.equal(await badge.innerText(),'1','older receipt must not clear a newer message');
      await open();
      await close();
      await badge.waitFor({state:'detached'});
      assert.deepEqual(writes,[id(103),id(103),id(104)]);
      assert.equal(await total.innerText(),'1');
      assert.equal(lists,2,'exact read receipt does not refetch the full friend list');
      contacts[0].unreadMessages=0;
      contacts[3].unreadMessages=0;
      contacts.push({id:id(40),displayName:'요청',status:'RECEIVED',unreadMessages:8,note:null});
      await reload.click();
      await total.waitFor({state:'detached'});
      assert.equal(await page.locator('.new-messages').count(),0);
      contacts.pop();
    }
    contacts[0].displayName='긴 친구 이름'.repeat(10);
    contacts[0].unreadMessages=129;
    await reload.click();
    await expectCount(first,'99+');
    assert.equal(await badge.getAttribute('aria-label'),'안 읽은 메시지 129건');
    assert.ok(await fits(),'overflow with 99+ at '+width);
    await page.screenshot({path:resolve(out,'long-'+width+'.png')});
    // Search the complete snapshot, including rows outside the first page, without marking messages read.
    if(width===390 || width===768){
      const beforeWrites=writes.length;
      for(let i=0;i<194;i++)contacts.push({id:id(1000+i),displayName:'친구 '+i,status:'FRIEND',
        note:i===193?'BookClub':null,unreadMessages:i===193?1:0,unreadThrough:i===193?id(2000):null});
      for(let i=0;i<24;i++)contacts.push({id:id(3000+i),displayName:'신청 '+i,status:i%2?'SENT':'RECEIVED',note:null});
      await reload.click();
      const search=page.getByRole('searchbox',{name:'친구 이름·내 메모 검색'});
      const requests=page.getByRole('button',{name:/친구 요청.*받은 12.*보낸 12/});
      await requests.waitFor();
      const beforeLists=lists;
      assert.equal(await requests.getAttribute('aria-expanded'),'false');
      const rows=page.locator('.friend-contact');
      assert.equal(await rows.count(),12);
      await page.getByRole('button',{name:/친구 더 보기/}).click();
      await page.locator('.friend-contact:focus').waitFor();
      assert.equal(await rows.count(),24);
      await search.fill('bookclub');
      assert.equal(await rows.count(),1);
      assert.match(await first.innerText(),/친구 193/);
      const unreadOnly=page.getByRole('button',{name:'안 읽음',exact:true});
      await unreadOnly.click();
      assert.equal(await unreadOnly.getAttribute('aria-pressed'),'true');
      await search.fill('준호');
      await page.getByText('검색 결과가 없어요.').waitFor();
      await page.getByRole('button',{name:'전체 보기',exact:true}).click();
      assert.equal(await rows.count(),12);
      await search.fill('신청 22');
      await page.getByRole('group',{name:'신청 22 친구 요청'}).getByRole('button',{name:'수락'}).waitFor();
      assert.equal(await rows.count(),0);
      assert.equal(lists,beforeLists);
      assert.equal(writes.length,beforeWrites);
    }
    assert.deepEqual(errors,[]);
    await page.close();
    console.log('PASS',width,'unread badges, distinct inbox, long names, receipts',writes.length);
  }
} finally { await browser.close(); }
