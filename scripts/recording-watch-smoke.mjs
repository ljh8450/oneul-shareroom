// Local Node 24 + Playwright Chrome, synthetic devices, transport and clock only.
import assert from 'node:assert/strict';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {build} from '../frontend/node_modules/vite/dist/node/index.js';
const {chromium}=await import(pathToFileURL(resolve(process.argv[2] || process.env.SHAREROOM_PLAYWRIGHT_MODULE)));
const root=resolve('frontend');
const entry=resolve(root,'src/watch-fixture.tsx').replaceAll('\\','/');
const bundle=await build({
  root,configFile:false,publicDir:false,logLevel:'error',
  plugins:[{name:'recording',enforce:'pre',
    resolveId(id){if(id.endsWith('watch-fixture.tsx'))return entry;},
    load(id){if(id===entry)return [
      'import {createRoot} from "react-dom/client";',
      'import {AiPanel} from "./features/ai/AiPanel";',
      'import {ConsentStream} from "./features/meeting/live/consentStream";',
      'const root=createRoot(document.querySelector("main"));',
      'const files=async()=>({items:[]});',
      'const feed=window.feed=new ConsentStream();',
      'window.render=(changes={})=>root.render(<AiPanel fileEntry={files} accountId={window.owner}',
      '  selectedView memberId="m" teamId="t" meetingId="a" leader consentStream={feed} onApplied={()=>{}} {...changes}/>);',
      'window.render();',
    ].join('\n');}
  }],
  define:{'process.env.NODE_ENV':'"production"'},
  build:{write:false,lib:{entry,formats:['iife'],name:'test'}},
});
const code=[bundle].flat()[0].output.find(item=>item.type==='chunk').code;
const browser=await chromium.launch({channel:'chrome',headless:true});
const errors=[];
try {
  const page=await browser.newPage({serviceWorkers:'block'});
  page.setDefaultTimeout(3500);
  page.on('pageerror',e=>errors.push(e.message));
  await page.route('**/*',route=>{
    const url=new URL(route.request().url());
    if(url.origin!=='https://watch.invalid') {errors.push('external');return route.abort();}
    if(url.pathname==='/app.js')return route.fulfill({contentType:'text/javascript',body:code});
    if(url.pathname==='/')return route.fulfill({contentType:'text/html',body:
      '<!doctype html><meta charset="utf-8"><main></main><script src="/app.js"></script>'});
    return route.abort();
  });
  await page.addInitScript(()=>{
    window.owner='12345678-1111-4111-8111-000000000001';
    window.epoch='a'.repeat(32);
    window.mode='ok';
    window.stats={record:0,display:0,open:0,stop:0,frames:[],ended:0,violations:[]};
    let now=10000;
    Object.defineProperty(performance,'now',{value:()=>now});
    window.advance=ms=>{now+=ms;};
    const timers=new Map();
    let key=-1;
    for(const [create,clear] of [['setTimeout','clearTimeout'],['setInterval','clearInterval']]) {
      const set=window[create].bind(window),del=window[clear].bind(window);
      window[create]=(f,ms,...args)=>{
        if(![900,1000,2000,60000].includes(ms))return set(f,ms,...args);
        timers.set(--key,{f,ms,repeat:create==='setInterval'});return key;
      };
      window[clear]=id=>{if(!timers.delete(id))del(id);};
    }
    window.has=ms=>[...timers.values()].some(t=>t.ms===ms);
    window.fire=async ms=>{
      const found=[...timers].find(([,t])=>t.ms===ms);
      if(!found)throw Error('Missing timer '+ms);
      const [id,t]=found;
      if(!t.repeat)timers.delete(id);
      await t.f();
    };
    window.tick=async()=>{advance(1000);await fire(1000);};
    window.pendingMic=Promise.withResolvers();
    window.fetch=async(path,options={})=>{
      const url=new URL(path,location.href);
      const reply=(data,status=200)=>new Response(JSON.stringify(data),{status});
      if(url.pathname.endsWith('/recording-consent/me')) {
        if(url.search==='?record=1') {
          stats.record++;
          if(new Headers(options.headers).get('X-Expected-Account')!==owner)
            stats.violations.push('viewer');
          if(mode==='deny')return reply({},403);
        } else stats.display++;
        return reply({allowed:true,ready:true,epoch:window.epoch,policyVersion:'meeting-audio-v1'});
      }
      if(options.method && options.method!=='GET')stats.violations.push('unexpected write');
      return reply(path.startsWith('/api/ai/jobs')?[]:{items:[]});
    };
    const stream=()=>{let stopped=false;return {getTracks:()=>[{stop(){if(!stopped)stats.stop++;stopped=true;}}]};};
    Object.defineProperty(navigator,'mediaDevices',{value:{async getUserMedia(){
      if(mode==='mic')await pendingMic.promise;return stream();
    }}});
    window.AudioContext=class {
      createMediaStreamDestination(){return {stream:stream()};}
      createMediaStreamSource(){return {connect(){}};}
      async resume(){} async close(){}
    };
    window.MediaRecorder=class {
      static isTypeSupported(){return true;}
      constructor(_,opts){this.mimeType=opts.mimeType;}
      start(){this.state='recording';window.started=true;}
      stop(){
        this.state='inactive';window.started=false;
        queueMicrotask(()=>{this.ondataavailable({data:new Blob(['marker'])});this.onstop();});
      }
    };
    window.WebSocket=class {
      static OPEN=1;
      constructor(url){
        if(!window.started || url!=='wss://watch.invalid/api/teams/t/meetings/a/recording-consent/me/watch')
          stats.violations.push('socket origin/scope/start');
        window.socket=this;stats.open++;
        queueMicrotask(()=>{
          if(mode==='legacy')return this.onclose({code:1006});
          if(mode==='blocked')return this.onclose({code:1008});
          this.readyState=1;this.onopen();
          if(mode!=='silent')this.answer('ready:'+(mode==='wrong'?'wrong':owner));
        });
      }
      answer(data){this.onmessage({data});}
      send(frame){
        stats.frames.push(frame);
        const n=stats.frames.length;
        if(frame!==n+':'+epoch)stats.violations.push('sequence');
        if(mode==='hold')return;
        if(mode==='drop')return this.onclose({code:1006});
        if(mode==='error')return this.onerror({});
        if(mode==='late')advance(901);
        this.answer(mode==='order'?'ok:2':mode==='reject'?'denied':'ok:'+n);
      }
      close(){if(this.readyState!==3)stats.ended++;this.readyState=3;}
    };
  });
  const button=name=>page.getByRole('button',{name,exact:true});
  const click=name=>button(name).evaluate(el=>{if(el.disabled)throw Error('disabled');el.click();});
  const stats=()=>page.evaluate(()=>window.stats);
  const init=async(mode='ok')=>{
    await page.goto('https://watch.invalid/');
    await click('회의 녹음');
    await page.waitForFunction(()=>window.has(2000));
    await page.evaluate(mode=>{window.mode=mode;stats.display=0;},mode);
  };
  const begin=async mode=>{
    await init(mode);await click('녹음 시작');
    await page.waitForFunction(()=>!!window.socket);
  };
  const discarded=async()=>{
    await page.waitForFunction(()=>!window.started&&!has(1000));
    assert.equal(await page.locator('audio').count(),0);
    const s=await stats();
    assert.equal(s.stop,1);assert.deepEqual(s.violations,[]);
  };
  const saved=async()=>{
    await page.locator('audio').waitFor();
    assert.deepEqual((await stats()).violations,[]);
  };
  await begin('ok');
  await page.evaluate(async()=>{
    for(let i=1;i<60;i++){
      await tick();
      if(i%2===0)await fire(2000);
    }
    advance(1000);await fire(60000);
  });
  await saved();
  const full=await stats();
  assert.equal(full.record,3);assert.equal(full.frames.length,59);
  assert.equal(full.display,0);assert.equal(full.ended,1);
  console.log('PASS 60s, start/end HTTP=3, watch=1, fresh ordered WS checks=59, duplicate panel GET=0');
  for(const mode of ['wrong','blocked','silent','order','reject','drop','error','late','timeout','duplicate','cancel','stalled']) {
    await begin(mode==='timeout'?'hold':mode);
    await page.evaluate(async mode=>{
      if(mode==='wrong'||mode==='blocked')return;
      if(mode==='cancel')return document.querySelectorAll('.ai-compose button').forEach(b=>{if(b.textContent==='녹음 취소')b.click();});
      if(mode==='stalled'){advance(60000);return fire(60000);}
      if(mode==='timeout'){void tick();advance(900);await fire(900);socket.answer('ok:1');return;}
      await tick();
      if(mode==='duplicate')socket.answer('ok:1');
    },mode);
    await discarded();
    assert.equal((await stats()).record,2,mode);
  }
  console.log('PASS wrong viewer, 1008, silent, out-of-order, rejection, disconnect, error, late, deadline, duplicate, cancel and stalled timer discard');
  for(const answer of ['ok:1','no']){
    await begin('hold');
    await page.evaluate(()=>{void tick();});
    await click('녹음 마치기');
    assert.equal((await stats()).record,2);
    await page.evaluate(answer=>socket.answer(answer),answer);
    if(answer==='ok:1'){await saved();assert.equal((await stats()).record,3);}
    else await discarded();
  }
  await begin('legacy');
  await page.evaluate(()=>tick());
  await click('녹음 마치기');
  await saved();
  assert.equal((await stats()).record,4);
  console.log('PASS stop waits for outstanding reply plus fresh final HTTP; pre-open 1006 uses fresh HTTP');
  await begin('ok');
  await page.evaluate(async()=>{
    Object.defineProperty(document,'hidden',{configurable:true,value:true});
    document.dispatchEvent(new Event('visibilitychange'));
    await tick();
    delete document.hidden;
    document.dispatchEvent(new Event('visibilitychange'));
  });
  assert.equal((await stats()).frames.length,1);
  await button('녹음 마치기').waitFor();
  await page.evaluate(()=>{window.mode='deny';});
  await click('녹음 마치기');
  await page.getByText(/동의 상태가 바뀌어 녹음을 폐기했어요/).waitFor();
  await discarded();
  assert.equal((await stats()).record,3);
  console.log('PASS hidden document with fresh tick continues; final HTTP denial discards');
  for(const change of [{accountId:'another'},{teamId:'other'},{meetingId:'other'},{memberId:'new'},{leader:false},'pagehide','view','signal']){
    await begin('ok');
    if(change==='view')await click('새 초안').then(()=>click('안건'));
    else await page.evaluate(change=>{
      if(change==='pagehide')dispatchEvent(new Event('pagehide'));
      else if(change==='signal'){window.epoch='b'.repeat(32);feed.receive('check');}
      else window.render(change);
    },change);
    await discarded();
    assert.equal((await stats()).ended,1);
    if(change==='signal')assert.ok((await stats()).display>0);
  }
  await init('mic');await click('녹음 시작');await click('녹음 준비 취소');
  await page.evaluate(()=>pendingMic.resolve());
  await page.waitForFunction(()=>stats.stop===1);
  assert.equal((await stats()).open,0);
  await init('deny');await click('녹음 시작');
  await page.getByText(/녹음을 시작할 수 없어요/).waitFor();
  assert.equal((await stats()).open,0);
  assert.deepEqual(errors,[]);
  console.log('PASS identity, membership, room, team, leader, navigation, change signal, late microphone cancellation, denied start');
} finally {await browser.close();}
