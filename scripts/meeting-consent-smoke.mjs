// Local Chrome + Playwright. Vite writes no assets, fetch and EventSource are synthetic.
import assert from 'node:assert/strict';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {build} from '../frontend/node_modules/vite/dist/node/index.js';

const {chromium}=await import(pathToFileURL(resolve(process.argv[2] || process.env.SHAREROOM_PLAYWRIGHT_MODULE)));
const root=resolve('frontend');
const entry=resolve(root,'src/consent-stream-fixture.tsx').replaceAll('\\','/');
const result=await build({
  root,configFile:false,publicDir:false,logLevel:'error',
  plugins:[{
    name:'consent-stream-fixture', enforce:'pre',
    resolveId(id) { if(id.endsWith('consent-stream-fixture.tsx')) return entry; },
    load(id) { if(id===entry) return [
      'import {createRoot} from "react-dom/client";',
      'import {MeetingPage} from "./features/meeting/MeetingPage";',
      'import {WorkspaceRefresh} from "./shared/api/useTeamRequests";',
      'import {LiveMeeting} from "./features/meeting/live/LiveMeeting";',
      'import {ConsentStream} from "./features/meeting/live/consentStream";',
      'import {AiPanel} from "./features/ai/AiPanel";',
      'const root=createRoot(document.querySelector("main"));',
      'const noop=()=>{};',
      'const files=async()=>({items:[]});',
      'window.enter=({revision=0,actor="actor",room="room",member="member",team="team"}={})=>{',
      '  Object.assign(window.session,{actor,member,room,team});',
      '  root.render(<WorkspaceRefresh.Provider value={{workspaceRevision:revision,checkingSession:false,navigating:false}}>',
      '    <MeetingPage key={team+room} teamId={team} meetingId={room} accountId={actor} finalize={false}',
      '      device="browser" active checkSession={noop}/></WorkspaceRefresh.Provider>);',
      '};',
      'window.cohort=()=>root.render(<>{Array.from({length:100},(_,i)=>{',
      '  const room=String(Math.floor(i/10));',
      '  const props={consentStream:new ConsentStream(),teamId:"team"+room,meetingId:"room"+room,',
      '      accountId:"actor"+i,leader:false,verified:true,checkSession:noop};',
      '  const memberId="member"+i;',
      '  return <div key={i}><LiveMeeting {...props} membershipId={memberId} materials={[]} members={[]}',
      '     meeting={{status:"COMPLETED"}} chatOpen={false} setChatOpen={noop} mobileView="" openFiles={noop} recheck={noop}/>',
      '     <AiPanel {...props} memberId={memberId} fileEntry={files} selectedView={false} onApplied={noop}/></div>;',
      '})}</>);',
    ].join('\n'); },
  }],
  define:{'process.env.NODE_ENV':'"production"'},
  build:{write:false,lib:{entry,formats:['iife'],name:'fixture'}},
});
const code=[result].flat()[0].output.find(asset=>asset.type==='chunk').code;
const browser=await chromium.launch({channel:process.argv[3] || 'chrome',headless:true});
const errors=[];
try {
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1200,height:800}});
  page.setDefaultTimeout(6500);
  page.on('pageerror',err=>errors.push(err.message));
  await page.route('**/*',route=>{
    const url=new URL(route.request().url());
    if (url.origin!=='https://meeting.invalid') {errors.push('unexpected origin');return route.abort();}
    if (url.pathname==='/app.js') return route.fulfill({contentType:'text/javascript',body:code});
    if (url.pathname==='/') return route.fulfill({contentType:'text/html',body:
      '<!doctype html><meta charset="utf-8"><style>.ai-review{position:absolute;left:0;top:0;background:white}</style><main></main><script src="/app.js"></script>'});
    return route.abort();
  });
  await page.addInitScript(()=>{
    // Exercise the real recording checks with inert objects, not a device.
    const media={getTracks:()=>[]};
    Object.defineProperty(navigator,'mediaDevices',{value:{getUserMedia:async()=>media}});
    window.AudioContext=class {
      createMediaStreamDestination(){return {stream:media};}
      createMediaStreamSource(){return {connect(){}};}
      async resume(){}
      async close(){}
    };
    window.MediaRecorder=class {
      static isTypeSupported(){return true;}
      start(){this.state='recording';}
      stop(){this.state='inactive';queueMicrotask(()=>this.onstop?.());}
    };
    const every=window.setInterval.bind(window),clear=window.clearInterval.bind(window);
    window.setInterval=(fn,ms,...args)=>{
      if(ms!==1000 || !window.captureInterval) return every(fn,ms,...args);
      window.recordingTick=fn;
      return -100000;
    };
    window.clearInterval=id=>{if(id===-100000) window.recordingTick=null; else clear(id);};
    const native=window.setTimeout.bind(window), cancel=window.clearTimeout.bind(window);
    const timers=new Map();
    let identifier=-1,now=Date.now();
    Date.now=()=>now;
    window.setTimeout=(fn,ms,...args)=>{
      if (![2000,15000,30000,120000].includes(ms)) return native(fn,ms,...args);
      timers.set(--identifier,{ms,run:()=>fn(...args)});
      return identifier;
    };
    window.clearTimeout=id=>{if (!timers.delete(id)) cancel(id);};
    window.count=ms=>[...timers.values()].filter(t=>t.ms===ms).length;
    window.fire=ms=>{
      let n=0;
      for(const [id,t] of [...timers]) if(t.ms===ms && timers.delete(id)) {n++;t.run();}
      if (!n) throw Error('missing timer '+ms);
      return n;
    };
    window.elapse=ms=>{now+=ms;};
    window.sources=[];
    window.EventSource=class extends EventTarget {
      static OPEN=1;
      static CLOSED=2;
      constructor(url) {
        super();
        this.url=url;
        this.readyState=0;
        window.sources.push(this);
        queueMicrotask(()=>this.open());
      }
      open() {this.readyState=1;this.onopen?.();}
      push(data) {this.dispatchEvent(new MessageEvent('consent',{data}));}
      error() {this.readyState=0;this.onerror?.();}
      close() {this.readyState=2;}
    };
    window.current=()=>window.sources.at(-1);
    window.session={};
    window.state={allowed:true,ready:true,epoch:'first',policyVersion:'meeting-audio-v1'};
    window.stats={reads:0,aborted:0,writes:0,loads:0};
    window.hold=false;
    window.held=[];
    window.fetch=async (path,options={})=>{
      const {pathname:p}=new URL(path,location.href);
      const respond=(body,status=200)=>new Response(JSON.stringify(body),{status,headers:{'Content-Type':'application/json'}});
      const {actor,member,team,room}=window.session;
      if (p.endsWith('/recording-consent/me')) {
        if(options.method==='PUT') {
          window.stats.writes++;
          const allowed=JSON.parse(options.body).allowed;
          Object.assign(state,{allowed,ready:allowed,epoch:'write'+stats.writes});
          return respond(state);
        }
        stats.reads++;
        const headers=new Headers(options.headers);
        const version=[state.policyVersion,state.epoch,state.allowed,state.ready].join(':');
        if(!window.hold && headers.get('X-Current-View')===version) {
          if (!headers.has('X-Expected-Account')) throw Error('missing viewer');
          stats.matches=(stats.matches??0)+1;
          return new Response(null,{status:204,headers:{'X-Same-View':'1'}});
        }
        const response=respond(state);
        if(!window.hold) return response;
        // Ignore cancellation on purpose. Late results must not restore a revoked decision.
        options.signal.addEventListener('abort',()=>stats.aborted++,{once:true});
        const deferred=Promise.withResolvers();
        window.held.push(()=>deferred.resolve(response));
        return deferred.promise;
      }
      if (p==='/api/csrf') return respond({token:'test',headerName:'X-CSRF-TOKEN',viewer:actor});
      if (p==='/api/me') return respond({id:actor,displayName:'멤버'});
      if (p==='/api/ai/jobs') {
        if(options.method==='POST') throw Error('unrequested AI start');
        return respond([{id:'example',kind:'TEAM_AGENDA',status:'REVIEW'},
          {id:'recording',kind:'MEETING_TRANSCRIPT',status:'REVIEW'}]);
      }
      if (p==='/api/ai/jobs/example') return respond({id:'example',kind:'TEAM_AGENDA',status:'REVIEW',
        applications:[],input:{text:'test'},result:{clusters:[],proposals:[]}});
      if (p==='/api/ai/jobs/recording') return respond({id:'recording',kind:'MEETING_TRANSCRIPT',status:'REVIEW',
        applications:[],input:{text:'test'},result:{transcriptText:'합성 전사',clusters:[],proposals:[]}});
      if (p==='/api/ai/jobs/recording/status') return respond({status:'REVIEW',inputDeleted:false});
      if(p==='/api/teams/'+team) return respond({
        team:{id:team,name:'팀',role:'LEADER'},
        members:[{accountId:actor,membershipId:member,displayName:'멤버',role:'LEADER'}],
      });
      if(p==='/api/teams/'+team+'/meetings/'+room) return respond({
        meeting:{id:room,teamId:team,title:'회의',status:'COMPLETED',summary:'기록'},
        materials:[],preparations:[],reminderEnabled:false});
      if(p.endsWith('/stage')) {stats.loads++;return respond({status:'NOT_STARTED',slide:null});}
      if(p.endsWith('/attendance')) return respond({version:1,entries:[],confirmedAt:null});
      if(p.endsWith('/minutes')) return respond({code:'NOT_FOUND'},404);
      return respond({items:[],nextCursor:null});
    };
  });
  const waitTimer=(ms,n=1)=>page.waitForFunction(([ms,n])=>window.count(ms)===n,[ms,n]);
  const reads=()=>page.evaluate(()=>window.stats.reads);
  const push=data=>page.evaluate(data=>window.current().push(data),data);
  const button=name=>page.getByRole('button',{name,exact:true});
  const click=name=>button(name).evaluate(el=>{if(el.disabled) throw Error('disabled control');el.click();});
  const status=()=>page.evaluate(()=>({reads:stats.reads,aborted:stats.aborted,writes:stats.writes}));
  const settle=()=>page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(()=>resolve()))));
  await page.goto('https://meeting.invalid/');
  await page.evaluate(()=>window.enter());
  await button('녹음 동의 철회').waitFor();
  await waitTimer(2000);
  assert.equal(await page.evaluate(()=>window.current().url),'/api/teams/team/meetings/room/events?consent=1');
  const legacy=await reads();
  await page.evaluate(()=>window.fire(2000));
  await waitTimer(2000);
  assert.equal(await reads(),legacy+1);
  assert.equal(await page.evaluate(()=>stats.matches),1);
  await button('녹음 동의 철회').waitFor();
  await push('check');
  await waitTimer(120000);
  const connected=await reads();
  assert.equal(connected,legacy+2);
  await page.evaluate(()=>{
    for(let i=0;i<11;i++) {elapse(10000);current().push('alive');}
  });
  await settle();
  assert.equal(await reads(),connected);
  await page.evaluate(()=>window.fire(120000));
  await waitTimer(120000);
  assert.equal(await reads(),connected+1);
  await page.evaluate(()=>{window.hold=true;current().push('check');});
  await page.waitForFunction(()=>held.length===1);
  const inflight=await status();
  await page.evaluate(()=>{elapse(10000);current().push('alive');current().push('alive');});
  await settle();
  assert.deepEqual(await status(),inflight);
  await page.evaluate(()=>{
    window.hold=false;
    Object.assign(state,{allowed:false,ready:false,epoch:'withdrawn'});
    current().push('check');
  });
  await button('이 회차 녹음에 동의').waitFor();
  await waitTimer(120000);
  assert.equal((await status()).aborted,inflight.aborted+1);
  await page.evaluate(()=>held.shift()());
  await settle();
  assert.equal(await button('녹음 동의 철회').count(),0);
  console.log('PASS opt-in URL, legacy 2s, healthy 120s, repeated alive no abort/GET, stale response fenced');

  await page.evaluate(()=>{elapse(15000);fire(15000);});
  await waitTimer(30000);
  assert.equal(await page.evaluate(()=>count(120000)),0);
  const prior=await reads();
  await push('alive');
  await waitTimer(120000);
  assert.equal(await reads(),prior+1);
  await page.evaluate(()=>{elapse(16000);current().push('alive');});
  await waitTimer(120000);
  await settle();
  assert.equal(await reads(),prior+2);
  await page.evaluate(()=>current().error());
  await waitTimer(30000);
  await push('alive');
  await settle();
  assert.equal(await page.evaluate(()=>count(120000)),0);
  await page.evaluate(()=>{current().open();current().push('check');});
  await waitTimer(120000);
  await page.evaluate(()=>window.dispatchEvent(new Event('offline')));
  await waitTimer(30000);
  const offline=await reads();
  await page.evaluate(()=>window.dispatchEvent(new Event('online')));
  await page.waitForFunction(()=>sources.length===2);
  await page.waitForFunction(n=>stats.reads>n,offline);
  await waitTimer(30000);
  await page.evaluate(()=>{sources[0].open();sources[0].push('check');sources[0].dispatchEvent(new Event('access-ended'));});
  await settle();
  assert.equal(await page.evaluate(()=>count(120000)),0);
  await push('check');
  await waitTimer(120000);
  console.log('PASS timeout and delayed heartbeat, reconnect, offline/online, discarded closed source, passive 30s');

  await page.evaluate(()=>{window.hold=true;});
  await click('이 회차 녹음에 동의');
  await page.waitForFunction(()=>held.length===1);
  await page.evaluate(()=>{window.hold=false;current().push('check');});
  await settle();
  await page.evaluate(()=>held.shift()());
  await waitTimer(120000);
  assert.equal((await status()).writes,0);
  await button('이 회차 녹음에 동의').click();
  await button('녹음 동의 철회').waitFor();
  await button('녹음 동의 철회').focus();
  await waitTimer(120000);
  assert.equal((await status()).writes,1);
  await click('요청 기록 2');
  await page.getByRole('button',{name:/안건 초안/}).evaluate(el=>el.click());
  await page.getByRole('region',{name:'초안 검토'}).waitFor();
  await waitTimer(120000);
  await page.evaluate(()=>{state.epoch='roster';current().push('check');});
  await settle();
  await waitTimer(120000);
  await page.getByRole('region',{name:'초안 검토'}).waitFor();
  await click('요청 기록 2');
  await page.getByRole('button',{name:/회의 녹음·전사/}).evaluate(el=>el.click());
  const transcript=page.getByLabel('전사 수정');
  await transcript.waitFor();
  await waitTimer(2000);
  await page.evaluate(()=>{window.hold=true;current().push('check');});
  await page.waitForFunction(()=>held.length===1);
  await transcript.waitFor({state:'detached'});
  await page.evaluate(()=>{window.hold=false;state.epoch='member-change';current().push('check');});
  await waitTimer(120000);
  await page.evaluate(()=>held.shift()());
  await settle();
  assert.equal(await transcript.count(),0);
  assert.equal(await button('결과 검토').count(),0);
  console.log('PASS transcript review 2s, hidden on check and never restored by late result after roster change');
  await click('회의 녹음');
  await waitTimer(2000);
  await push('check');
  await waitTimer(2000);
  await settle();
  await page.evaluate(()=>{window.captureInterval=true;});
  const starting=await reads();
  await click('녹음 시작');
  await page.waitForFunction(()=>!!window.recordingTick);
  assert.equal(await reads(),starting+2);
  await page.evaluate(()=>window.recordingTick());
  assert.equal(await reads(),starting+3);
  await page.evaluate(()=>{state.epoch='new-member';return window.recordingTick();});
  await page.getByText('녹음을 취소했어요.').waitFor();
  assert.equal(await page.evaluate(()=>window.recordingTick),null);
  console.log('PASS synthetic recorder 2 pre-start checks, 1s independent poll, changed epoch discards recording');
  await click('녹음 동의 철회');
  await button('이 회차 녹음에 동의').waitFor();
  assert.equal((await status()).writes,2);
  console.log('PASS change while opting in cancels PUT, later explicit grant, active transcript 2s, withdrawal');

  // Same viewer with a new workspace session, then a rejoined membership,
  // a different viewer and another room must all start without inherited health.
  for (const next of [{revision:1},{revision:2,member:'rejoined'},{revision:3,actor:'next'},
    {revision:4,actor:'next',room:'other'},{revision:5,team:'another'}]) {
    const before=await page.evaluate(()=>sources.length);
    await page.evaluate(args=>window.enter(args),next);
    await page.waitForFunction(n=>sources.length>n,before);
    await waitTimer(30000);
    await page.evaluate(()=>{for(const s of sources.slice(0,-1)){s.open();s.push('alive');}});
    await settle();
    assert.equal(await page.evaluate(()=>count(120000)),0);
    await push('check');
    await waitTimer(120000);
  }
  await page.evaluate(()=>current().dispatchEvent(new Event('access-ended')));
  await page.locator('.ai-review button').first().waitFor({state:'detached'});
  assert.equal(await page.evaluate(()=>count(15000)),0);
  console.log('PASS focused button and unrelated review stay at 120s, session/member/viewer/team/room rebind, access ended');

  await page.goto('https://meeting.invalid/');
  await page.evaluate(()=>window.cohort());
  await waitTimer(2000,100);
  const initial=await reads();
  assert.equal(initial,100);
  const paths=await page.evaluate(()=>sources.map(s=>s.url));
  assert.equal(paths.length,100);
  assert.equal(new Set(paths).size,10);
  assert.ok(paths.every(path=>path.endsWith('/events?consent=1')));
  await page.evaluate(()=>{for (const s of sources) s.push('check');});
  await waitTimer(120000,100);
  assert.equal(await reads(),initial+100);
  // 0 <= t < 1800 seconds. t=0 is the initial check. Advance 179 heartbeats
  // and 14 backstops, separately accounting for connection setup.
  for(let block=1;block<=15;block++) {
    const n=await page.evaluate(last=>{
      for(let pulse=0;pulse<(last?11:12);pulse++) {
        elapse(10000);
        for(const s of sources) s.push('alive');
      }
      return last?0:fire(120000);
    },block===15);
    assert.equal(n,block===15?0:100);
    await waitTimer(120000,100);
  }
  const total=await reads();
  assert.equal(total-initial,1500);
  assert.equal(await page.evaluate(()=>stats.matches),1400);
  assert.equal((await status()).writes,0);
  assert.deepEqual(errors,[]);
  console.log('PASS AI_CONSENT_COHORT '+JSON.stringify({clients:100,rooms:10,seconds:1800,
    modeledPriorPolls:90000,initialReads:initial,firstCheckReads:100,backstopReads:1400,
    aliveFrames:17900,totalReads:total,externalRequests:0,clock:'synthetic'}));
} finally {
  await browser.close();
}
