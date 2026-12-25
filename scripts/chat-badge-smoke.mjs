// Run after npm run build in frontend. Intercept every HTTP and WebSocket request.
// Node 24, local Playwright Core and Chrome. The real client runs on a virtual clock.
import assert from 'node:assert/strict';
import {resolve,sep} from 'node:path';
import {pathToFileURL} from 'node:url';
import {setTimeout as wait} from 'node:timers/promises';

const {chromium}=await import(pathToFileURL(resolve(process.argv[2] || process.env.SHAREROOM_PLAYWRIGHT_MODULE)));
const browser=await chromium.launch({channel:'chrome',headless:true});
const root=resolve('frontend/dist');
const origin='https://chat.invalid';
const friend={id:'11111111-1111-4111-8111-111111111111',status:'FRIEND',displayName:'합성',note:null};
const room='/api/friends/'+friend.id+'/chat';
const errors=[];
async function until(check,label){
  for(let n=0;n<180;n++){ if(await check())return;await wait(20); }
  throw Error('Not observed: '+label);
}
async function setup(capability=true) {
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1280,height:800}});
  page.setDefaultTimeout(4500);
  page.on('pageerror',e=>errors.push(e.message));
  await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
  await page.clock.install();
  const account={id:'viewer',displayName:'멤버',today:'2026-12-25',timeZone:'Asia/Seoul'};
  const state={requests:[],counts:0,me:0,entries:0,posts:0,rooms:0,sockets:[],httpCount:1,head:1,account};
  const item=(n,mine=true)=>({id:String(n),sequence:n,mine,name:'멤버',body:'글'+n,createdAt:'2026-12-25T01:00:00Z'});
  await page.route('**/*',route=>{
    const req=route.request();
    const {pathname:path,origin:host,searchParams}=new URL(req.url());
    if(host!==origin) {errors.push('external request');return route.abort();}
    if(!path.startsWith('/api/')) {
      const file=resolve(root,/^\/(assets|icons)\//.test(path)?path.slice(1):'index.html');
      assert.ok(file.startsWith(root+sep));
      return route.fulfill({path:file});
    }
    const json=body=>route.fulfill({json:body});
    if(path==='/api/me'){state.me++;return json(account);}
    if(path==='/api/csrf')return json({token:'fixture',headerName:'X-CSRF-TOKEN',viewer:account.id});
    if(path==='/api/friends/entry'){state.entries++;return json({account,viewer:account.id,items:[friend]});}
    if(path==='/api/friends')return json({viewer:account.id,items:[friend]});
    if(path==='/api/teams')return json({items:[]});
    if(path==='/api/inbox/unread-count'){
      state.counts++;
      if(state.confirmView) {
        const headers=req.headers();
        assert.equal(headers['x-expected-account'],account.id);
        if(headers['x-current-view']===state.httpCount+':0'){
          state.matches=(state.matches??0)+1;
          return route.fulfill({status:204,headers:state.unconfirmed?{}:{'X-Same-View':'1'}});
        }
      }
      return json({viewer:account.id,notices:state.httpCount,interactions:0});
    }
    if(path.startsWith('/api/interactions/read-chat/')){
      state.posts++;
      const headers=req.headers();
      if(req.method()!=='POST'||headers['x-inbox-count']!=='1'||headers['x-csrf-token']!=='fixture'||
          headers['x-expected-account']!==account.id)errors.push('receipt headers');
      return route.fulfill({status:204,headers:{'X-Inbox-Viewer':account.id,'X-Inbox-Count':'11'}});
    }
    if(path===room) {
      state.rooms++;
      const after=Number(searchParams.get('after'));
      return json({viewer:account.id,items:Array.from({length:state.head},(_,i)=>state.head-i)
        .filter(n=>n>after).map(n=>item(n)),nextCursor:null});
    }
    return route.fulfill({status:404,json:{}});
  });
  await page.routeWebSocket('**/*',socket=>{
    if(socket.url()!=='wss://chat.invalid'+room+'/live'){errors.push('unexpected socket');return socket.close();}
    state.sockets.push(socket);
    socket.onMessage(value=>state.requests.push(value));
    socket.send(JSON.stringify({type:'ready',viewer:account.id,badge:capability}));
  });
  const count=()=>page.locator('#inbox-unread').evaluateAll(nodes=>Number(nodes[0]?.textContent??0));
  const check=async n=>until(async()=>await count()===n,'badge '+n);
  const socket=()=>state.sockets.at(-1);
  const push=()=>page.evaluate(()=>navigator.serviceWorker.dispatchEvent(new MessageEvent('message',{data:'inbox-changed'})));
  const advance=async ms=>{await page.clock.runFor(ms);await wait(70);};
  const extra=async()=>{await push();await advance(500);};
  const response=(seq,count)=>socket().send(JSON.stringify({type:'badge',seq,count}));
  const incoming=(mine=true)=>{
    const previous=state.head++;
    socket().send(JSON.stringify({type:'message',previous,message:item(state.head,mine)}));
  };
  const visibility=hidden=>page.evaluate(hidden=>{
    Object.defineProperty(document,'hidden',{configurable:true,value:hidden});
    Object.defineProperty(document,'visibilityState',{configurable:true,value:hidden?'hidden':'visible'});
    document.dispatchEvent(new Event('visibilitychange'));
  },hidden);
  await page.goto(origin+'/friends#chat-'+friend.id);
  await until(()=>state.rooms===2 && state.sockets.length===1,'HTTP reconciliation');
  await check(1);
  await page.clock.pauseAt(new Date(await page.evaluate(()=>Date.now())+800));
  assert.equal(state.counts,1);
  return {page,state,socket,check,count,push,extra,advance,response,incoming,visibility};
}
try {
  {
    const {page,state,extra,advance,push,response,incoming,check,socket}=await setup();
    await push();await push();
    await advance(499);
    assert.deepEqual(state.requests,[]);
    await advance(1);
    assert.deepEqual(state.requests,['badge:1']);
    incoming();response(1,2);
    await check(2);
    await extra();
    response(2,3);incoming();
    await check(3);
    await until(async()=>await page.locator('.chat-bubble').count()===3,'both frame orders');
    response(2,99);
    await wait(70);
    await check(3);
    assert.equal(state.counts,1);
    assert.deepEqual(state.requests,['badge:1','badge:2']);
    // Another push while a prior request is unresolved must perform a fresh HTTP read.
    await extra();
    state.httpCount=4;
    await extra();
    await check(4);
    response(3,99);
    await wait(50);
    await check(4);
    assert.equal(state.counts,2);
    await extra();
    state.httpCount=5;
    await page.evaluate(()=>window.dispatchEvent(new CustomEvent('shareroom:inbox-changed',{detail:{manual:true}})));
    await check(5);
    response(4,99);await wait(50);await check(5);
    assert.equal(state.counts,3);
    await extra();response(5,0);
    await check(0);
    incoming(false);
    await until(async()=>await page.locator('.chat-bubble').count()===4,'visible message');
    await page.locator('.chat-message').last().evaluate(el=>el.scrollIntoView());
    await advance(100);
    await push();
    await advance(6100);
    await check(11);
    assert.equal(state.posts,1);
    assert.equal(state.counts,3);
    assert.deepEqual(state.requests,['badge:1','badge:2','badge:3','badge:4','badge:5']);
    // Bad sequence retires only the optional badge channel. Chat remains usable.
    await extra();state.httpCount=6;response(4,99);
    await check(6);
    assert.equal(state.counts,4);
    incoming();
    await until(async()=>await page.locator('.chat-bubble').count()===5,'chat still visible');
    state.httpCount=7;await extra();await check(7);
    assert.equal(state.requests.length,6);
    assert.equal(state.counts,5);
    assert.equal(state.sockets.length,1);
    assert.ok(socket());
    console.log('PASS paired chat and badge in both orders, 0 extra GET on success, busy/manual HTTP, duplicate, zero, valid CSRF receipt, wrong sequence');
    await page.close();
  }
  for(const mode of ['legacy','invalid','malformed','timeout','closed','hidden','account','navigation','quiet']) {
    const {page,state,socket,extra,advance,response,check,visibility}=await setup(mode==='legacy'?'true':true);
    state.httpCount=9;
    if(mode==='quiet') {
      await advance(61000);
      assert.deepEqual(state.requests,[]);
      await check(9);
    } else {
      await extra();
      assert.deepEqual(state.requests,mode==='legacy'?[]:['badge:1']);
      if(mode==='invalid')response(1,-1);
      if(mode==='malformed')socket().send('{');
      if(mode==='timeout'){
        await advance(1499);
        assert.equal(state.counts,1);
        await advance(1);
        await check(9);
        response(1,99);
      }
      if(mode==='closed')await socket().close({code:1008});
      if(mode==='hidden'){
        await visibility(true);
        await extra();await advance(1600);
        assert.equal(state.counts,1);
        await visibility(false);
        await until(()=>state.me>0,'visibility session');
      }
      if(mode==='account') {
        state.account.id='other';
        await page.evaluate(()=>dispatchEvent(new StorageEvent('storage',{key:'shareroom:session-changed'})));
        await until(()=>state.entries===2,'changed viewer session via /friends/entry');
      }
      if(mode==='navigation'){
        await page.locator('a[href="/teams"]').first().evaluate(link=>link.click());
        await until(()=>state.me>0 && page.url()===origin+'/teams','navigation session');
        await advance(1600);
      }
      await check(9);
      await wait(60);
      await check(9);
    }
    assert.equal(state.counts,2,mode);
    console.log('PASS',mode,'HTTP initial=1 fresh=1');
    await page.close();
  }
  {
    const {page,state,extra,check}=await setup(false);
    state.confirmView=true;
    await extra();
    await until(()=>state.matches===1,'authorized HTTP count unchanged');
    await check(1);
    state.httpCount=7;
    await extra();
    await check(7);
    state.unconfirmed=true;
    await extra();
    await until(()=>state.matches===2,'missing confirmation');
    await check(0);
    assert.equal(state.counts,4);
    console.log('PASS fallback HTTP unchanged, changed, missing confirmation hides stale badge');
    await page.close();
  }
  assert.deepEqual(errors,[]);
} finally {await browser.close();}
