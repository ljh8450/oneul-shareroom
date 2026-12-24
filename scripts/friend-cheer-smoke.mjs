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
    const posts = [], saved = new Map();
    const me = 'qa', friend = '00000000-0000-4000-8000-000000000001';
    const path = '/api/friends/'+friend+'/chat';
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
      if(p==='/api/me') return json({id:me,displayName:'다온',today:'2026-12-24',timeZone:'Asia/Seoul'});
      if(p==='/api/inbox/unread-count') return json({viewer:me,notices:0,interactions:0});
      if(p==='/api/csrf') return json({token:'qa',headerName:'X-CSRF-TOKEN'});
      if(p==='/api/friends') return json({viewer:me,items:people});
      if(req.method()==='POST') {
        const key=req.headers()['idempotency-key'], body=req.postDataJSON();
        posts.push({key,body,p});
        if(status===404) people=people.slice(1);
        else saved.set(key,body.body); // Server committed but the first response was lost.
        return route.fulfill({status});
      }
      if(p===path) return json({viewer:me,items:Array.from(saved.values(),(body,i)=>({
        id:'message'+i,body,mine:true,createdAt:'2026-12-24T00:00:00Z',name:'다온',
      })),nextCursor:null});
      return route.fulfill({status:404});
    });
    const button=name=>page.getByRole('button',{name,exact:true});
    const open=button('지우 님에게 응원');
    const modal=page.locator('.friend-cheer-dialog');
    const shot=async name=>{
      await page.mouse.move(0,0);
      await page.screenshot({path:resolve(out,name+'-'+width+'.png'),animations:'disabled'});
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth &&
        [...document.querySelectorAll('.friend-row,.friend-list,dialog[open]')].every(el=>el.scrollWidth<=el.clientWidth)));
    };
    await page.goto(origin+'/friends');
    await open.waitFor();
    assert.equal(await page.locator('.friend-cheer').count(),3,'no cheer for pending requests');
    assert.ok((await open.boundingBox()).height>=44);
    await shot('friends');
    await open.click();
    await modal.getByText('둘만 보는 친구 채팅으로 보내요.').waitFor();
    await button('달성을 축하해요').click();
    assert.equal(await button('달성을 축하해요').getAttribute('aria-pressed'),'true');
    await shot('choose');
    await page.keyboard.press('Escape');
    await modal.waitFor({state:'hidden'});
    assert.deepEqual(posts,[]);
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
    assert.deepEqual(posts,[0,1].map(()=>({p:path,key:posts[0].key,body:{body:'🏆 달성을 축하해요'}})));
    await page.locator('.friend-contact').first().click();
    await page.locator('.chat-feed').getByText('🏆 달성을 축하해요',{exact:true}).waitFor();
    await shot('delivered');
    await button('채팅 닫기').click();
    await open.click();
    await button('응원 보내기').click();
    await modal.waitFor({state:'hidden'});
    assert.deepEqual(Array.from(saved.values()),['🏆 달성을 축하해요','✨ 응원해요']);
    status=404;
    await open.click();
    await button('응원 보내기').click();
    await page.getByText('더 이상 이 친구에게 응원을 보낼 수 없어요.').waitFor();
    await open.waitFor({state:'hidden'});
    assert.equal(posts.length,4);
    assert.equal(posts[3].p,path);
    assert.equal(saved.size,2);
    await page.close();
    console.log('PASS',width,'friend eligibility, cancel, choices, private delivery, retry key, lost access, overflow');
  }
  assert.deepEqual(errors,[]);
} finally {
  await browser.close();
}
