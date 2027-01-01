// node scripts/fast-return-smoke.mjs /path/to/playwright-core/index.mjs [frontend/dist]
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const {chromium,webkit}=await import(pathToFileURL(resolve(process.argv[2])));
const dist=resolve(process.argv[3]??'frontend/dist');
const origin='https://qa.invalid';
for(const engine of [chromium,webkit]){
 const browser=await engine.launch(engine===chromium?{channel:'chrome'}:{});
 try{
 for(const width of [390,1366])for(const size of [0,3,60]){
  const p=await browser.newPage({viewport:{width,height:844},serviceWorkers:'block'});
  p.setDefaultTimeout(5000);
  const errors=[],files=[];
  let actor='a',gate,deny=false;
  p.on('pageerror',e=>{errors.push(e.message);console.error(e.message)});
  await p.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
  await p.route('**/*',async r=>{
   const u=new URL(r.request().url()),path=u.pathname;
   if(u.origin!==origin)return r.abort();
   if(r.request().isNavigationRequest())return r.fulfill({path:resolve(dist,'index.html'),headers:{'server-timing':'app'}});
   if(/^\/(assets|icons)\/[\w.-]+$/.test(path)){
    files.push(path);
    return r.fulfill({path:resolve(dist,path.slice(1))});
   }
   const account={id:actor,displayName:'테스트',today:'2027-01-01',timeZone:'Asia/Seoul'};
   const items=Array.from({length:actor==='a'?size:0},(_,i)=>({id:'user'+i,displayName:'사적인이름'+i,status:'FRIEND',note:null}));
   const data={
    '/api/me':account,'/api/friends/entry':{account,viewer:actor,items},
    '/api/friends':{viewer:actor,items},
    '/api/teams':{items:items.map(i=>({id:i.id,name:i.displayName,role:'MEMBER'}))},
    '/api/inbox/unread-count':{viewer:actor,notices:size,interactions:0},
    '/api/notices':{items:items.map(i=>({id:i.id,teamId:i.id,title:i.displayName,body:'비밀',readAt:null,createdAt:'2027-01-01T01:00:00Z'})),unreadCount:size,nextCursor:null},
    '/api/interactions':{viewer:actor,items:[]},
    '/api/csrf':{headerName:'X-CSRF-TOKEN',token:'fixture',viewer:actor},
    '/api/friends/invitations':{token:'a'.repeat(40)}
   };
   if(path==='/api/me'||path==='/api/friends/entry')await gate?.promise;
   if(deny&&path==='/api/teams')return r.fulfill({status:403,json:{}});
   return data[path]?r.fulfill({json:data[path]}):r.fulfill({status:404,json:{}});
  });
  const nav=k=>p.locator('.workspace-nav a[href="/'+k+'"]').click();
  const ready=k=>p.locator(({teams:'.joined-directory .directory-count',friends:'.friend-list button[aria-label="새로고침"]',inbox:'.notice-row,.inbox-empty'})[k]).first().waitFor();
  const recent=p.locator('[data-recent-summary]');
  try{
   if(size===0){
    gate=Promise.withResolvers();
    await p.goto(origin+'/',{waitUntil:'domcontentloaded'});
    await p.waitForFunction(()=>performance.getEntriesByType('resource').some(e=>e.name.includes('TodayPage-')));
    assert.equal(await p.locator('.workspace-nav').count(),0);
    gate.resolve();
   }
   await p.goto(origin+'/teams');await ready('teams');
   for(const k of ['friends','inbox']){await nav(k);await ready(k)}
   for(const k of ['teams','friends','inbox']){
    gate=Promise.withResolvers();
    await nav(k);await recent.waitFor();
    assert((await recent.innerText()).includes(String(size)));
    assert(!/사적인이름|비밀/.test(await p.locator('body').innerText()));
    assert.equal(await recent.locator('a,button').count(),0);
    assert(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    gate.resolve();await ready(k);await recent.waitFor({state:'detached'});
   }
   assert(!files.some(f=>f.includes('/esm-')));
   if(size===3){
    await nav('friends');await ready('friends');
    await p.getByRole('button',{name:'친구 추가',exact:true}).first().click();
    await p.getByText('초대 링크와 QR 만들기',{exact:true}).click();
    await p.locator('.friend-add svg title').waitFor({state:'attached'});
    assert(files.some(f=>f.includes('/esm-')));
    await p.keyboard.press('Escape');
   }
   if(size===60)await p.evaluate(()=>{
    const now=performance.now.bind(performance);
    Object.defineProperty(performance,'now',{value:()=>now()+13000});
   });
   else await p.evaluate(()=>document.dispatchEvent(new Event('visibilitychange')));
   gate=Promise.withResolvers();await nav('teams');
   await p.locator('.page-opening').waitFor();assert.equal(await recent.count(),0);
   gate.resolve();await ready('teams');
   actor='b';await p.evaluate(()=>dispatchEvent(new StorageEvent('storage',{key:'shareroom:session-changed'})));
   await p.locator('.directory-empty').waitFor();
   gate=Promise.withResolvers();await nav('inbox');await p.locator('.page-opening').waitFor();
   assert.equal(await recent.count(),0);gate.resolve();await ready('inbox');
   deny=true;await nav('teams');await p.getByText(/팀 목록을 불러오지 못했어요/).waitFor();
   await nav('inbox');await ready('inbox');gate=Promise.withResolvers();await nav('teams');
   await p.locator('.page-opening').waitFor();assert.equal(await recent.count(),0);
   assert.deepEqual(errors,[]);
   console.log('PASS',engine.name(),width,size);
  }finally{gate?.resolve();await p.close()}
 }
 }finally{await browser.close()}
}
