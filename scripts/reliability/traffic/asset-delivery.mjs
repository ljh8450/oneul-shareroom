// Node 24, Chrome. Pass playwright-core/index.mjs, the old dist, and the candidate dist.
// Use real loopback HTTP: Playwright interception would disable the browser cache.
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { brotliCompressSync, constants, gzipSync } from 'node:zlib';

const [, , pw, before, after] = process.argv;
const {chromium} = await import(pathToFileURL(resolve(pw)));
const id = '11111111-1111-4111-8111-111111111111';
const date = new Date(Date.now()+9*3600_000).toISOString().slice(0,10);
const account = {id,displayName:'시험',timeZone:'Asia/Seoul',today:date};
const day = {date,timeZone:account.timeZone,tasks:[],meetings:[],events:[],unplannedTasks:[],progress:{total:0,done:0}};
const badge = {viewer:id,notices:1,interactions:0};
const panels = {viewer:id,date,badge,stages:{items:[]},routine:{date,entries:[],templateId:null,templates:[]},
  reflection:{reflection:null,candidates:[]},week:{days:[{date,planned:3,completed:1,routineCompleted:0}]},
  targets:[],jobs:[],files:{items:[],nextCursor:null}};
const sum = files => Object.fromEntries(['raw','br','gzip'].map(key=>[key,files.reduce((n,f)=>n+f[key].length,0)]));
function bundle(dir) {
  const assets = new Map();
  for(const file of readdirSync(join(dir,'assets'))) {
    assert.match(file,/^[A-Za-z0-9_-]+-[A-Za-z0-9_-]{8}\.(?:js|css)$/);
    const raw = readFileSync(join(dir,'assets',file));
    const br = brotliCompressSync(raw,{params:{[constants.BROTLI_PARAM_MODE]:constants.BROTLI_MODE_TEXT,
      [constants.BROTLI_PARAM_QUALITY]:11,[constants.BROTLI_PARAM_SIZE_HINT]:raw.length}});
    assets.set('/assets/'+file,{raw,br,gzip:gzipSync(raw)});
  }
  return {assets,html:readFileSync(join(dir,'index.html'))};
}

async function run(browser,dist,candidate) {
  const {assets,html}=bundle(dist);
  let requests=[],fail='',errors=0;
  const server=createServer((req,res)=>{
    const path=new URL(req.url,'http://127.0.0.1').pathname;
    res.setHeader('Cache-Control','no-store');
    if(assets.has(path)){
      if(fail && path.includes(fail)){res.writeHead(404);res.end();return;}
      const file=assets.get(path);
      const coding=req.headers['accept-encoding']?.includes('br')?'br':'gzip';
      const body=file[coding];
      const socket=req.socket;
      const initial=socket.bytesWritten;
      res.writeHead(200,{'Content-Type':path.endsWith('.js')?'text/javascript':'text/css',
        'Cache-Control':'private, max-age=31536000, immutable','Content-Encoding':coding,
        'Content-Length':body.length,Vary:'Accept-Encoding'});
      const record={file,body:body.length,coding,path};
      requests.push(record);
      res.end(body,()=>{record.http=socket.bytesWritten-initial;});
      return;
    }
    if(path.startsWith('/api/')){
      const data=path==='/api/me'?(req.headers['x-include-today']==='1'?{account,viewer:id,day}:account):
        path==='/api/today/panels'?panels:path==='/api/inbox/unread-count'?badge:null;
      res.writeHead(data?200:404,{'Content-Type':'application/json','X-Today-Panels':'1'});
      res.end(JSON.stringify(data??{}));
      return;
    }
    if(req.headers['sec-fetch-dest']==='document'){
      res.writeHead(200,{'Content-Type':'text/html; charset=utf-8','Content-Security-Policy':
        "default-src 'self'; img-src 'self' data:; connect-src 'self'; style-src 'self' 'unsafe-inline'"});
      res.end(html);return;
    }
    res.writeHead(404);res.end();
  });
  await new Promise(ok=>server.listen(0,'127.0.0.1',ok));
  const origin='http://127.0.0.1:'+server.address().port;
  const report={all:{count:assets.size,...sum([...assets.values()])}};
  console.error('Static files',report.all);
  try{
    for(const width of [390,1280]){
      const page=await browser.newPage({viewport:{width,height:840},serviceWorkers:'block'});
      page.setDefaultTimeout(12000);
      page.on('pageerror',e=>{ errors++; console.error(e.message); });
      await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
      for(const phase of ['cold','warm']){
        requests=[];
        await page.goto(origin+'/today');
        await page.locator('.weekly-stats').waitFor({state:'attached'}).catch(async e=>{
          console.error('Synthetic test headings',await page.locator('h1,h2').allTextContents());
          throw e;
        });
        await page.getByRole('navigation',{name:'주요 탐색'}).waitFor();
        const perf=await page.evaluate(()=>performance.getEntriesByType('resource')
          .filter(x=>new URL(x.name).pathname.startsWith('/assets/')).map(x=>[x.transferSize,x.encodedBodySize]));
        const result={count:requests.length,...sum(requests.map(r=>r.file)),
          responseBody:requests.reduce((n,r)=>n+r.body,0),http1:requests.reduce((n,r)=>n+r.http,0),
          resourceTiming:perf.reduce((n,p)=>n+p[0],0),resources:perf.length};
        if(phase==='warm') assert.equal(requests.length,0);
        else {
          assert.ok(requests.every(r=>r.coding==='br' && r.http>r.body));
          assert.equal(result.responseBody,result.br);
          assert.ok(!requests.some(r=>/Formatted-|MeetingPage-|TeamHome-|OperationsPage-/.test(r.path)));
        }
        report[width+'-'+phase]=result;
        await page.goto('about:blank');
      }
      await page.close();
    }
    if(candidate){
      const page=await browser.newPage({serviceWorkers:'block'});
      page.setDefaultTimeout(12000);
      page.on('pageerror',()=>errors++);
      await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
      for(const [url,heading] of [['/teams/'+id,'팀을 열 수 없어요'],['/teams/'+id+'/meetings/'+id,'회차를 열 수 없어요'],['/operations','운영 화면을 열 수 없어요']]){
        await page.goto(origin+url);
        await page.getByRole('heading',{name:heading,exact:true}).waitFor();
      }
      fail='TodayPage-';
      await page.goto(origin+'/today');
      await page.getByRole('alert').filter({hasText:'새로고침'}).waitFor();
      await page.getByRole('navigation',{name:'주요 탐색'}).waitFor();
      fail='';
      await page.getByRole('button',{name:'새로고침',exact:true}).click();
      await page.locator('.weekly-stats').waitFor({state:'attached'});
      await page.close();
      report.deniedRoutes=3;
      report.staleChunkRecovery=true;
    }
    assert.equal(errors,0);
    return report;
  } finally {
    server.closeAllConnections();
    server.close();
  }
}
const browser=await chromium.launch({channel:'chrome',args:['--disable-background-networking',
  '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1']});
try {
  const old=await run(browser,before,false), next=await run(browser,after,true);
  assert.ok(next.all.br<old.all.br*1.1);
  assert.ok(next['390-cold'].http1<old['390-cold'].http1);
  console.log(JSON.stringify({chrome:browser.version(),before:old,after:next},null,2));
} finally { await browser.close(); }
