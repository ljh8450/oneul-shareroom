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
const id = '12345678-1234-4567-8123-123456789abc';
const pushes = [
  [{url:'/inbox',tag:'notice-'+id},'새 알림이 도착했어요.'],
  [{url:'/personal-reminders/'+id,tag:'personal-'+id},'개인 일정 알림이에요.'],
  [{url:'/teams/'+id+'/meetings/'+id,tag:'meeting-'+id+'-1'},'회차가 곧 시작돼요.'],
];
const report = [];
const server=createServer((req,res)=>{
  const path=new URL(req.url,'http://localhost').pathname;
  if(path==='/push-worker.js')return res.writeHead(200,{'Content-Type':'text/javascript'}).end(workerScript);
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
  await page.reload();
  assert.equal(await page.evaluate(()=>navigator.serviceWorker.controller?.scriptURL),origin+'/push-worker.js');
  report.push('PASS actual service worker registration and scope');
  if(!useWebKit){
    await page.evaluate(()=>{window.updates=0;navigator.serviceWorker.addEventListener('message',e=>{if(e.data==='inbox-changed')window.updates++;});});
    for (const [payload,body] of pushes) {
      const worker=context.serviceWorkers()[0];
      await worker.evaluate(()=>{self.observedNotification=undefined;});
      await deliverPush(page,origin,{...payload,body:'private text'},body);
      report.push('PASS synthetic CDP delivery '+payload.url);
    }
    assert.equal(await page.evaluate(()=>window.updates),1);
  }
  const handlers={},opened=[],seen=[];
  let windows=[];
  runInNewContext(workerScript,{URL,self:{location:{origin},addEventListener:(key,callback)=>{handlers[key]=callback;},
    registration:{showNotification:async(title,opts)=>{seen.push(opts);}},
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
  for(const payload of [{url:'/inbox',tag:'bad'},{url:'/personal-reminders/'+id,tag:'notice-'+id},{url:'https://qa.invalid',tag:'notice-'+id}])
    handlers.push({data:{json:()=>payload},waitUntil:()=>assert.fail('unexpected delivery')});
  assert.deepEqual(seen,[]);
  let focused=false;
  windows=[{url:origin+'/',navigate:async()=>({focus:async()=>{focused=true;}})}];
  await click('/inbox');assert.ok(focused);
  windows=[{url:origin+'/',navigate:async()=>({focus:async()=>{throw Error('discarded');}})}];
  await click('/inbox');assert.equal(opened.length,5);
  report.push('PASS worker handler fixtures for invalid payloads, clicks, reusing and restoring windows');
  console.log(report);
  writeFileSync(resolve(out,'worker.json'),JSON.stringify(report,null,2));
}finally{
  await browser?.close();
  server.close();
}
