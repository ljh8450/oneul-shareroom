// Node 24, local Playwright and Chrome. Bundle in memory. Intercept every request.
import assert from 'node:assert/strict';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {build} from '../frontend/node_modules/vite/dist/node/index.js';

const {chromium} = await import(pathToFileURL(resolve(process.argv[2])));
const root=resolve('frontend');
const entry=resolve(root,'src/ai-consent-fixture.tsx').replaceAll('\\','/');
const bundle=await build({
  root, configFile:false, publicDir:false, logLevel:'error',
  plugins:[{
    name:'consent-fixture',enforce:'pre',
    resolveId(id) { if(id.endsWith('ai-consent-fixture.tsx')) return entry; },
    load(id) {
      if(id===entry) return [
        'import {createRoot} from "react-dom/client";',
        'import {AiPanel} from "./features/ai/AiPanel";',
        'import {MeetingFeedbackPanel} from "./features/meeting/live/MeetingFeedback";',
        'const scope={accountId:"actor",teamId:"team",meetingId:"meeting",leader:true};',
        'createRoot(document.querySelector("main")).render(location.pathname==="/groups"',
        '  ? <MeetingFeedbackPanel {...scope} membershipId="m" members={[]} materials={[]} revision={0} verified canWrite checkSession={()=>{}}/>',
        '  : <AiPanel {...scope} memberId="m" selectedView={false} fileEntry={async()=>({items:[]})} onApplied={()=>{}}/>);',
      ].join('\n');
    }
  }],
  define:{'process.env.NODE_ENV':'"production"'},
  build:{write:false,lib:{entry,formats:['iife'],name:'fixture'}}
});
const code=[bundle].flat()[0].output.find(asset=>asset.type==='chunk').code;
const browser=await chromium.launch({channel:process.argv[3] ?? 'chrome',headless:true});
try {
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1060,height:830}});
  page.setDefaultTimeout(5000);
  const errors=[], unknown=[], writes=[];
  const state={allowed:false,ready:false,epoch:'first',policyVersion:'meeting-audio-v1'};
  let reads=0,api=0, hold=null,deny=false;
  const consent='/recording-consent/me';
  const feedback = Array.from({length:4},(_,i)=>({
    id:'f'+i, sequence:5-i, kind:'QUESTION', body:'질문', anchor:{kind:'SLIDE',pageOrSlide:i%2+1,sourceVersion:1,x:null,y:null},
    status:i<2?'RESOLVED':'OPEN', authorMembershipId:'m', version:i+1, createdAt:'2028-02-28T11:00:00Z',
  }));
  page.on('pageerror',e=>errors.push(e.message));
  await page.addInitScript(()=>{
    // Only the consent and idle polling delays are manual. React and IntersectionObserver run normally.
    const schedule=window.setTimeout.bind(window), cancel=window.clearTimeout.bind(window);
    const pending=new Map();
    let id=-1;
    window.setTimeout=(f,ms,...args)=>{
      if (![2000,30000].includes(ms)) return schedule(f,ms,...args);
      pending.set(--id,{ms,run:()=>f(...args)});
      return id;
    };
    window.clearTimeout=key=>{ if (!pending.delete(key)) cancel(key); };
    window.delays=()=>[...pending.values()].map(t=>t.ms);
    window.advance=ms=>{
      for (const [key,timer] of pending) if(timer.ms===ms) {
        pending.delete(key);
        timer.run();
        return;
      }
      throw Error('Missing timer '+ms+' (scheduled '+window.delays()+')');
    };
  });
  await page.route('**/*',async route=>{
    const req=route.request(), url=new URL(req.url()), path=url.pathname;
    if (url.origin!=='https://ai.invalid') {unknown.push('external');return route.abort();}
    if(path==='/'||path==='/groups') return route.fulfill({contentType:'text/html',body:
      '<!doctype html><meta charset="utf-8"><main></main><div style="height:2400px"></div><script src="/app.js"></script>'});
    if(path==='/app.js') return route.fulfill({contentType:'text/javascript',body:code});
    if(!path.startsWith('/api/')) return route.abort();
    api++;
    if (req.method()!=='GET') writes.push({path,body:req.postDataJSON()});
    const respond=json=>route.fulfill({json});
    if(path==='/api/me') return respond({id:'actor',displayName:'합성',today:'2028-02-29',timeZone:'Asia/Seoul'});
    if(path==='/api/csrf') return respond({headerName:'X-CSRF-TOKEN',token:'fixture'});
    if(path.endsWith(consent)) {
      if(req.method()==='PUT') {
        state.allowed=req.postDataJSON().allowed;
        state.ready=state.allowed;
        state.epoch='epoch'+writes.length;
      } else {
        reads++;
        if(hold) await hold.promise;
        if(deny) return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
      }
      return respond(state);
    }
    if(path==='/api/ai/jobs' && req.method()==='GET') return respond([]);
    if(path.endsWith('/feedback')) return respond({items:feedback,nextCursor:null});
    if(path.endsWith('/feedback-transfers')) {
      if(req.method()==='POST') return respond({feedbackIds:req.postDataJSON().feedbackIds,createdIds:['task']});
      return respond({items:[],nextMeetingId:null});
    }
    unknown.push(path);
    return route.abort();
  });
  const button=name=>page.getByRole('button',{name,exact:true});
  const waitDelay=ms=>page.waitForFunction(ms=>window.delays().length===1&&window.delays()[0]===ms,ms);
  const tick=async ms=>{
    await waitDelay(ms);
    await page.evaluate(ms=>window.advance(ms),ms);
  };
  const scrollAway=()=>page.evaluate(()=>window.scrollTo(0,document.body.scrollHeight));
  const scrollBack=()=>page.evaluate(()=>window.scrollTo(0,0));
  await page.goto('https://ai.invalid/');
  await waitDelay(30000);
  assert.equal(reads,1);
  for(let n=0;n<3;n++) await tick(30000);
  await waitDelay(30000);
  assert.equal(reads,4);
  await scrollAway();
  await page.getByText('동의 상태를 확인하고 있어요.').waitFor();
  assert.deepEqual(await page.evaluate(()=>window.delays()),[]);
  hold=Promise.withResolvers();
  const entered=page.waitForRequest(req=>req.url().endsWith(consent));
  await scrollBack();
  await entered;
  assert.equal(await button('이 회차 녹음에 동의').isEnabled(),false);
  hold.resolve();hold=null;
  await waitDelay(30000);
  assert.equal(await button('이 회차 녹음에 동의').isEnabled(),true);
  assert.equal(reads,5);
  console.log('PASS consent passive 90s GET=4 incl. first, offscreen timer=0, immediate resume blocked until checked');

  await button('이 회차 녹음에 동의').focus();
  await waitDelay(2000);
  await button('이 회차 녹음에 동의').evaluate(el=>el.blur());
  await waitDelay(30000);

  // Simulate a different tab changing the roster between the display read and an opt-in.
  state.epoch='other';
  const press=name=>button(name).evaluate(el=>el.click());
  await press('이 회차 녹음에 동의');
  await page.getByText(/상태가 바뀌었어요/).waitFor();
  assert.equal(writes.length,0);
  await waitDelay(30000);
  await press('이 회차 녹음에 동의');
  await button('녹음 동의 철회').waitFor();
  await waitDelay(2000);
  await scrollAway();
  await tick(2000);
  await waitDelay(2000);
  await scrollBack();
  await press('녹음 동의 철회');
  await button('이 회차 녹음에 동의').waitFor();
  await waitDelay(30000);
  assert.deepEqual(writes.map(w=>w.body.allowed),[true,false]);
  await press('회의 녹음');
  await waitDelay(2000);
  await scrollAway();
  await tick(2000);
  await waitDelay(2000);
  deny=true;
  await tick(2000);
  await page.getByText('회차 접근 권한을 확인해 주세요.').waitFor();
  assert.equal(await button('이 회차 녹음에 동의').count(),0);
  deny=false;
  await tick(2000);
  await button('이 회차 녹음에 동의').waitFor();
  console.log('PASS changed epoch no write, opted-in and recording view 2s even offscreen, withdrawal, access lost/recovered');

  await page.goto('https://ai.invalid/groups');
  const select=page.getByRole('combobox',{name:/불러온 의견 4건/});
  await select.waitFor();
  await page.getByText('질문 · 질문 · 같은 의견 4건').waitFor();
  const initial=api;
  await select.selectOption('LOCATION');
  const section=page.getByRole('region',{name:'질문과 피드백'});
  assert.equal(await section.locator('h4').count(),2);
  await section.getByLabel('슬라이드 의견 선택').first().check();
  await select.selectOption('STATUS');
  assert.deepEqual(await section.locator('h4').allTextContents(),['열림','해결됨']);
  await select.selectOption('TEXT');
  assert.equal(api,initial);
  await button('선택한 1건 옮기기').click();
  await page.getByText(/내 할 일 1건에 연결/).waitFor();
  assert.deepEqual(writes.at(-1).body.feedbackIds,['f0']);
  assert.equal(writes.length,3);
  assert.deepEqual(unknown,[]);
  assert.deepEqual(errors,[]);
  console.log('PASS feedback 4 rows, location/status/text grouping extra API=0, selected ID preserved, AI requests=0');
} finally {
  await browser.close();
}
