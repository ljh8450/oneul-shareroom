// node scripts/pwa-delivery-smoke.mjs <playwright-core/index.mjs> <output> [--webkit]
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createServer } from 'node:http';
import { runInNewContext } from 'node:vm';
import assert from 'node:assert/strict';
import { deliverPush } from './push-browser-smoke.mjs';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
mkdirSync(out,{recursive:true});
const useWebKit = process.argv.includes('--webkit');
const dist = resolve('frontend/dist');
const workerScript = readFileSync(resolve(dist,'push-worker.js'),'utf8');
let servedScript = workerScript;
const id = '12345678-1234-4567-8123-123456789abc';
const preparations = [
  '팀장 준비 · 진행 순서와 준비 상태를 확인하세요.',
  '멤버 준비 · 회차 자료와 내 담당 항목을 확인하세요.',
];
const pushes = [
  [{url:'/inbox',tag:'notice-'+id},'새 알림이 도착했어요.', [
    '친구가 응원을 보냈어요.', '친구가 달성을 축하해 줬어요.', '친구가 팀에 초대했어요.',
    '친구 요청이 도착했어요.', '친구가 요청을 수락했어요.', '친구 채팅에 새 메시지가 있어요.',
    '팀 채팅에 새 메시지가 있어요.', '통화 채팅에 새 메시지가 있어요.',
    '팀에서 응원을 받았어요.', '팀에서 달성 축하를 받았어요.', '새 팀 공지가 올라왔어요.',
    '나에게 보낸 팀 알림이 있어요.', '팀 회차 일정이 변경됐어요.', '다음 회차 준비 사항을 확인하세요.',
    '새 회의록이 공개됐어요.', '회의록에서 담당자로 지정됐어요.', ...preparations,
  ]],
  [{url:'/personal-reminders/'+id,tag:'personal-'+id},'개인 일정 알림이에요.', [
    '루틴 알림 시간이에요.', '할 일 알림 시간이에요.', '개인 일정 알림 시간이에요.',
  ]],
  [{url:'/teams/'+id+'/meetings/'+id,tag:'meeting-'+id+'-1'},'회차가 곧 시작돼요.', preparations],
];
const report = [];
const server=createServer((req,res)=>{
  const path=new URL(req.url,'http://localhost').pathname;
  if(path==='/push-worker.js')return res.writeHead(200,{'Content-Type':'text/javascript','Cache-Control':'no-store'}).end(servedScript);
  if(path==='/manifest.webmanifest')return res.writeHead(200,{'Content-Type':'application/manifest+json'}).end(readFileSync(resolve(dist,'manifest.webmanifest')));
  if(/^\/icons\/[a-z0-9-]+\.png$/.test(path))return res.writeHead(200,{'Content-Type':'image/png'}).end(readFileSync(resolve(dist,'.'+path)));
  res.writeHead(200,{'Content-Type':'text/html'}).end('<link rel="manifest" href="/manifest.webmanifest"><title>Test</title>');
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const origin='http://127.0.0.1:'+server.address().port;
let browser;
try{
  browser=useWebKit?await webkit.launch():await chromium.launch({channel:'chrome'});
  const context=await browser.newContext();
  if(!useWebKit)await context.grantPermissions(['notifications'],{origin});
  const page=await context.newPage();
  await page.goto(origin);
  const scope=await page.evaluate(async()=>{
    await navigator.serviceWorker.register('/push-worker.js',{updateViaCache:'none'});
    return (await navigator.serviceWorker.ready).scope;
  });
  assert.equal(scope,origin+'/');
  await page.waitForFunction(() => navigator.serviceWorker.controller?.state === 'activated', null, {timeout: 10000});
  await page.reload();
  assert.equal(await page.evaluate(()=>navigator.serviceWorker.controller?.scriptURL),origin+'/push-worker.js');
  report.push('PASS actual service worker registration, scope and first-page claim');
  if(!useWebKit){
    await page.evaluate(()=>{window.updates=0;navigator.serviceWorker.addEventListener('message',e=>{if(e.data==='inbox-changed')window.updates++;});});
    for (const [payload,fallback,allowed] of pushes) {
      for (const [body,expected] of [['private text',fallback],[allowed[0],allowed[0]]]) {
        const worker=context.serviceWorkers()[0];
        await worker.evaluate(()=>{self.observedNotification=undefined;});
        await deliverPush(page,origin,{...payload,title:'private title',body},expected);
      }
      report.push('PASS synthetic CDP delivery, fixed copy and fallback '+payload.url);
    }
    await page.waitForFunction(() => window.updates >= 2, null, {timeout: 5000});
    assert.equal(await page.evaluate(()=>window.updates),2);
  }
  // A byte change at the same script URL must take over with the current tab still open.
  servedScript += '\n// local update fixture\n';
  await page.evaluate(async () => {
    const registration = await navigator.serviceWorker.ready;
    window.previousWorker = navigator.serviceWorker.controller;
    await registration.update();
  });
  await page.waitForFunction(async () => {
    const registration = await navigator.serviceWorker.ready;
    const current = navigator.serviceWorker.controller;
    return current !== window.previousWorker && current?.state === 'activated'
      && current === registration.active && !registration.waiting;
  }, null, {timeout: 10000});
  report.push('PASS worker update activated without closing or reloading the page');
  const handlers={},opened=[],seen=[];
  let windows=[];
  runInNewContext(workerScript,{URL,self:{location:{origin},addEventListener:(key,callback)=>{handlers[key]=callback;},
    registration:{showNotification:async(title,opts)=>{seen.push({title,...opts,data:{...opts.data}});}},
    clients:{matchAll:async()=>windows,openWindow:async url=>opened.push(url)}}});
  async function click(url){
    let promise;
    handlers.notificationclick({notification:{data:{url},close(){}},waitUntil:p=>{promise=p;}});
    await promise;
  }
  for(const [payload] of pushes)await click(payload.url);
  await click('/notifications');
  assert.deepEqual(opened,[...pushes.map(([p])=>origin+p.url),origin+'/notifications']);
  for(const path of ['https://outside.invalid','//other.invalid','/inbox?next=outside','/teams/'+id])await click(path);
  assert.equal(opened.length,4);
  for(const payload of [{url:'/inbox',tag:'bad'},{url:'/personal-reminders/'+id,tag:'notice-'+id},
    {url:'/teams/'+id+'/meetings/'+id,tag:'meeting-'+id+'-0'},{url:'https://qa.invalid',tag:'notice-'+id}])
    handlers.push({data:{json:()=>({...payload,body:'친구가 응원을 보냈어요.'})},waitUntil:()=>assert.fail('unexpected delivery')});
  handlers.push({data:{json:()=>{throw Error('invalid JSON');}},waitUntil:()=>assert.fail('unexpected delivery')});
  assert.deepEqual(seen,[]);
  const known = new Set(pushes.flatMap(([,fallback,allowed]) => [fallback,...allowed]));
  let cases = 0;
  for (const [payload,fallback,allowed] of pushes) {
    const bodies = [...known,undefined,null,42,{},[allowed[0]],'private text',allowed[0]+' private text',' '+allowed[0]];
    for (const body of bodies) {
      let pending;
      handlers.push({data:{json:()=>({...payload,body,title:'private title',data:'private data'})},
        waitUntil:p=>{pending=p;}});
      await pending;
      assert.deepEqual(seen.splice(0), [{
        title:'오늘, 공유함', body:allowed.includes(body) ? body : fallback,
        icon:'/icons/icon-192.png?v=2', tag:payload.tag, data:{url:payload.url},
      }]);
      cases++;
    }
  }
  report.push('PASS '+cases+' destination-specific notification checks including legacy and private payloads');
  let focused=false;
  windows=[{url:origin+'/',navigate:async()=>({focus:async()=>{focused=true;}})}];
  await click('/inbox');assert.ok(focused);
  windows=[{url:origin+'/',navigate:async()=>({focus:async()=>{throw Error('discarded');}})}];
  await click('/inbox');assert.equal(opened.length,5);
  report.push('PASS worker handler fixtures for invalid payloads, clicks, reusing and restoring windows');
  opened.length=0;
  const demo = {url:origin+'/demo.html', navigate:()=>assert.fail('notification replaced the demo tab')};
  windows=[demo,{...demo,url:origin+'/demo-app.html#teams'}];
  await click('/inbox');
  assert.deepEqual(opened,[origin+'/inbox']);
  const workspaceActions=[];
  windows=[{...demo,url:demo.url+'?preview=1#today'},{
    url:origin+'/today', navigate:async target=>{
      workspaceActions.push(target);
      return {focus:async()=>workspaceActions.push('focus')};
    },
  }];
  await click('/inbox');
  assert.deepEqual(workspaceActions,[origin+'/inbox','focus']);
  assert.equal(opened.length,1);
  report.push('PASS notification clicks leave the demo untouched and open or reuse a workspace tab');
  console.log(report);
  writeFileSync(resolve(out,'worker.json'),JSON.stringify(report,null,2));
}finally{
  await browser?.close();
  server.close();
}
