// Run from the repository root. Use a preinstalled Playwright and Chrome.
// Vite bundles only in memory. Both variants use local synthetic responses.
// No real login, microphone, application server, database or AI provider.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { build } from '../frontend/node_modules/vite/dist/node/index.js';

const {chromium} = await import(pathToFileURL(resolve(process.argv[2])));
const baseline = '35d4387';
const root = resolve('frontend');
const file = name => resolve(root,'src',name).replaceAll('\\','/');
const entry = file('ai-reuse-fixture.tsx');
const origin = 'https://ai.invalid';
const jobs = '/api/ai/jobs';
const sample = [
  ['date','2028-02-29'], ['time','15:05'], ['datetime-local','2028-02-29T15:05'],
];

async function bundle(before) {
  const source = new Map();
  if (typeof before==='string') {
    // Supply the unmodified checkout for a local comparison without changing either tree.
    for(const name of ['AiPanel.tsx','aiApi.ts','FieldAssistant.tsx']) {
      const path='features/ai/'+name;
      source.set(file(path),readFileSync(resolve(before,'frontend/src',path),'utf8'));
    }
  } else if (before) {
    for (const name of ['ai/FieldAssistant','ai/AiPanel','meeting/MeetingPage']) {
      const path = 'features/'+name+'.tsx';
      source.set(file(path), execFileSync('git', ['show',baseline+':frontend/src/'+path], {encoding:'utf8'}));
    }
  }
  source.set(entry, [
    'import {createRoot} from "react-dom/client";',
    'import {FieldReview} from "./features/ai/FieldAssistant";',
    'import {AiPanel} from "./features/ai/AiPanel";',
    'import {fileEntry} from "./features/meeting/attachmentEntry";',
    'import {getAttachments} from "./features/meeting/catalogApi";',
    'import {MeetingPage} from "./features/meeting/MeetingPage";',
    'const root=createRoot(document.querySelector("main"));',
    'let serial=0;',
    'window.openField=({actor,type,attributes})=>{',
    '  const field=document.createElement("input"); field.id="target"; field.type=type;',
    '  for(const [k,v] of Object.entries(attributes)) field.setAttribute(k,v);',
    '  document.getElementById("target").replaceWith(field);',
    '  root.render(<FieldReview key={++serial} field={field} accountId={actor} close={()=>root.render(null)}/>);',
    '};',
    'window.openHistory=()=>root.render(<AiPanel key={++serial} accountId="actor" selectedView',
    '  fileEntry={fileEntry(signal=>getAttachments(null,null,signal,"actor"))} onApplied={()=>{}}/>);',
    'window.openMeeting=()=>root.render(<MeetingPage key={++serial} teamId="team" meetingId="meeting"',
    '  accountId="actor" device="browser" active finalize={false} checkSession={()=>{}}/>);',
  ].join('\n'));
  const result = await build({
    root, configFile:false, publicDir:false, logLevel:'error', mode:'test',
    plugins:[{name:'ai-reuse-fixture', enforce:'pre',
      resolveId(id) { if(id.endsWith('ai-reuse-fixture.tsx')) return entry; },
      load(id) { return source.get(id.replaceAll('\\','/')); },
    }],
    define:{'process.env.NODE_ENV':'"production"'},
    build:{write:false,minify:false,lib:{entry,formats:['iife'],name:'fixture'}},
  });
  const assets = [result].flat()[0].output;
  return {
    code:assets.find(a=>a.type==='chunk').code,
    css:assets.filter(a=>a.fileName.endsWith('.css')).map(a=>a.source).join('\n'),
  };
}

async function fixture(browser, before) {
  const {code,css} = await bundle(before);
  const page = await browser.newPage({serviceWorkers:'block',viewport:{width:375,height:720}});
  page.setDefaultTimeout(12000);
  const errors = [], writes = [];
  const state = {actor:'actor',job:null,mode:'ok',status:0,details:0,expected:'',input:''};
  page.on('pageerror',error=>errors.push(error.stack));
  await page.addInitScript(()=>{
    // Exercise recording controls with a byte marker. Never open a device.
    Object.defineProperty(navigator,'mediaDevices',{value:{
      getUserMedia: async()=>({getTracks:()=>[]}),
    }});
    window.MediaRecorder = class {
      static isTypeSupported(){return true;}
      constructor(stream,opts){this.mimeType=opts.mimeType;}
      start(){this.state='recording';}
      stop(){
        this.state='inactive';
        this.ondataavailable({data:new Blob([Uint8Array.of(1)])});
        this.onstop();
      }
    };
  });
  await page.route('**/*',async route=>{
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;
    const respond = (json,status=200)=>route.fulfill({json,status});
    if(url.origin!==origin) { errors.push('unexpected origin'); return route.abort(); }
    if(path==='/') return route.fulfill({contentType:'text/html',body:
      '<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">' +
      '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; script-src \'self\'; style-src \'unsafe-inline\'; media-src data:; connect-src https://ai.invalid">' +
      '<style>'+css+' @media(max-width:640px){[data-mobile-hidden=true]{display:none}}</style>' +
      '<input id="target"><main></main><script src="/app.js"></script>'});
    if(path==='/app.js') return route.fulfill({contentType:'text/javascript',body:code});
    if(path==='/api/csrf') return respond({headerName:'X-CSRF-TOKEN',token:'fixture',viewer:state.actor});
    if(request.method()!=='GET'){
      if(request.method()!=='POST' || (path!==jobs && path!==jobs+'/'+state.job?.id+'/retry')){
        errors.push('unexpected mutation'); return route.abort();
      }
      const data = request.postDataJSON();
      const headers = request.headers();
      if(headers['x-expected-account']!==state.actor || !headers['idempotency-key'] ||
         headers['x-csrf-token']!=='fixture') errors.push('missing request protection');
      if(path===jobs && (!data.externalConsent || data.text!==state.input)) errors.push('unexpected consent or text');
      writes.push({path,actor:state.actor,kind:data.kind,correction:data.correctedTranscript,compact:url.search==='?omitMedia=1'});
      const failed = state.mode==='failed';
      state.job={id:path===jobs?'job-'+writes.length:state.job.id,
        kind:data.kind ?? state.job.kind, input:{text:data.text,fieldAssist:data.fieldAssist},
        status:failed?'FAILED':'REVIEW',errorCode:failed?'PROVIDER_FAILED':null,applications:[],
        result:failed?null:{fieldSuggestion:state.expected,transcriptText:data.correctedTranscript,
          proposals:[],clusters:[]}};
      return respond(state.job,202);
    }
    if(path===jobs) return respond(state.job?[state.job]:[]);
    if(path===jobs+'/'+state.job?.id+'/status'){
      state.status++;
      return respond({status:state.job.status,inputDeleted:false});
    }
    if(path===jobs+'/'+state.job?.id){
      state.details++;
      if(state.checkCompact && (url.search!=='?omitMedia=1' || request.headers()['x-expected-account']!==state.actor))
        errors.push('unexpected review projection');
      if(typeof state.mode==='number') return respond({code:'AUTH_REQUIRED'},state.mode);
      if(state.mode==='deleted') return respond({...state.job,input:{deleted:true}});
      if(state.mode==='canceled') return respond({...state.job,status:'CANCELED',result:null});
      return respond(state.job);
    }
    if(path==='/api/teams/team') return respond({
      team:{id:'team',name:'스터디',role:'MEMBER'},
      members:[{accountId:'actor',membershipId:'member',displayName:'참여자',role:'MEMBER'}]});
    if(path==='/api/teams/team/meetings/meeting') return respond({
      meeting:{id:'meeting',teamId:'team',title:'합성 회차',status:'UNSCHEDULED'},
      materials:[],preparations:[],reminderEnabled:false});
    if(path.endsWith('/recording-consent/me')) return respond({allowed:false,ready:false,epoch:'a'});
    if(path.endsWith('/attendance')) return respond({version:1,entries:[],confirmedAt:null});
    if(path.endsWith('/minutes')) return respond({code:'NOT_FOUND'},404);
    if(path.startsWith('/api/')) return respond({items:[]});
    return route.abort();
  });
  await page.goto(origin);
  const button = name=>page.getByRole('button',{name,exact:true});
  const click = name=>button(name).evaluate(node=>{
    if(node.disabled) throw Error('disabled '+node.textContent);
    node.click();
  });
  const input = page.locator('.field-assist textarea');
  const consent = page.getByRole('checkbox',{name:/외부 AI로 처리/});
  const field = async (actor,type,text,expected,attributes={})=>{
    state.actor=actor; state.input=text.trim(); state.expected=expected;
    await page.evaluate(args=>window.openField(args),{actor,type,attributes});
    await input.fill(text);
  };
  const confirm = async expected=>{
    assert.equal(await page.locator('#target').inputValue(),'');
    assert.equal(await page.getByLabel('반영할 값',{exact:true}).inputValue(),expected);
    await click('입력칸에 넣기');
    await page.locator('dialog').waitFor({state:'detached'});
    assert.equal(await page.locator('#target').inputValue(),expected);
  };
  const close = async()=>{
    assert.deepEqual(errors,[]);
    await page.close();
  };
  return {page,state,writes,field,button,click,input,consent,confirm,close};
}

const local = '외부 전송 없이 입력값 확인';
const repeat = '이전 제안 다시 보기';
const back = '원문 다시 편집';

async function compare(browser,before) {
  const {state,writes,field,button,click,consent,confirm,close} = await fixture(browser,before);
  try {
    // Measure demand without a simulated rejection so that the same tasks finish
    // in both variants. Only the text-generation demand is compared with 30.
    for(let i=0;i<100;i++){
      const exact=i<70;
      const [type,wanted]=exact?sample[i%sample.length]:['time','15:00'];
      await field('actor-'+i,type,exact?wanted:'오후 세 시',wanted);
      if(before) assert.equal(await button(local).count(),0);
      if(!before && exact) await click(local);
      else {
        await consent.check();
        await click('값 제안받기');
      }
      if(!exact){
        await click(back);
        if(before) await click('값 제안받기');
        else { assert.equal(await consent.isChecked(),false); await click(repeat); }
      }
      await confirm(wanted);
    }
    assert.equal(writes.length,before?130:30);
    assert.ok(writes.every(row=>row.kind==='PERSONAL_PLAN' && row.path===jobs));
    assert.equal(new Set(writes.map(row=>row.actor)).size,before?100:30);
    assert.equal(state.details,before?0:30);
    assert.equal(state.status,0);
    return {actors:100,local:before?0:70,starts:writes.length,statusReads:state.status,
      detailReads:state.details,excessDemand:Math.max(0,writes.length-30)};
  } finally { await close(); }
}

async function boundaries(browser) {
  const {page,state,writes,field,button,click,input,consent,confirm,close} = await fixture(browser,false);
  const edited = '수정한 전사로 다시 제안';
  try {
    await field('actor','date','2027-02-29','',{min:'2027-01-01',max:'2028-03-01'});
    for(const bad of ['2027-02-29','2028-03-02','내일','2028-2-1','2028-03-01T12:00']){
      await input.fill(bad);
      assert.equal(await button(local).count(),0);
      assert.ok(await button('값 제안받기').isDisabled());
    }
    await input.fill('2028-03-01');
    await button(local).click();
    await page.evaluate(()=>{document.querySelector('#target').value='2028-02-29';});
    await button('입력칸에 넣기').click();
    await page.getByText(/입력칸이 바뀌었어요/).waitFor();
    assert.equal(await page.locator('#target').inputValue(),'2028-02-29');
    await click('닫기');
    await field('actor','time','15:01','',{step:'300'});
    await click(local);
    await page.getByText(/시간 간격/).waitFor();
    assert.equal(writes.length,0);
    await click('닫기');

    // An explicit request with the same input is allowed. A changed source has
    // no shortcut to an older suggestion and requires consent again.
    await field('actor','time','오후 세 시','15:00');
    await consent.check(); await click('값 제안받기'); await click(back);
    assert.ok(await button('AI에 새 제안 요청').isDisabled());
    await consent.check(); await click('AI에 새 제안 요청'); await click(back);
    assert.equal(writes.length,2);
    await input.fill('오후 네 시');
    assert.equal(await button(repeat).count(),0);
    assert.ok(await button('값 제안받기').isDisabled());
    await click('닫기');
    for (const mode of [401,403,404,'deleted','canceled']){
      await field('actor','time','오후 세 시','15:00');
      await consent.check(); await click('값 제안받기'); await click(back);
      state.mode=mode;
      const count=writes.length;
      await click(repeat);
      await page.getByRole('alert').waitFor();
      assert.equal(await button(repeat).count(),0);
      assert.equal(await button('입력칸에 넣기').count(),0);
      assert.equal(writes.length,count);
      await click('닫기');
      state.mode='ok';
    }

    await field('actor','time','오후 세 시','15:00');
    await consent.check(); await click('값 제안받기'); await click(back);
    const accepted=writes.length;
    state.mode=503;
    await click(repeat);
    await button('결과 다시 확인').waitFor();
    await click(back);
    state.mode='ok';
    await click(repeat);
    await confirm('15:00');
    assert.equal(writes.length,accepted);

    state.mode='failed';
    await field('actor','time','오후 세 시','15:00');
    await consent.check(); await click('값 제안받기');
    await page.getByRole('alert').waitFor();
    const retry=jobs+'/'+state.job.id+'/retry';
    state.mode='ok'; await click('값 제안받기'); await confirm('15:00');
    assert.equal(writes.at(-1).path,retry);

    const first=writes.length;
    await field('actor','text','','기록');
    await button('녹음 시작').click();
    await button('녹음 마치기').click();
    await click('동의하고 받아쓰기');
    await click('녹음 화면으로 돌아가기');
    await click(repeat);
    await click('녹음 화면으로 돌아가기');
    assert.equal(writes.length,first+1);
    assert.equal(writes.at(-1).kind,'PERSONAL_AUDIO');
    await click('동의하고 새 받아쓰기 요청');
    await click('녹음 화면으로 돌아가기');
    assert.equal(writes.length,first+2);
    await click('닫기');

    state.job={id:'transcript',kind:'PERSONAL_AUDIO',input:{},applications:[],status:'REVIEW',
      result:{transcriptText:'원래 내용',clusters:[],proposals:[]}};
    await page.evaluate(()=>window.openHistory());
    await click('요청 기록 1');
    await page.getByRole('button',{name:/음성 메모.*검토 가능/}).click();
    const text=page.getByLabel('전사 수정');
    assert.ok(await button(edited).isDisabled());
    await text.fill(' 원래 내용 ');
    assert.ok(await button(edited).isDisabled());
    const count=writes.length;
    await text.fill('수정 내용');
    assert.ok(await button(edited).isEnabled());
    await click(edited);
    await page.getByText('같은 전사로 새 제안 받기').click();
    assert.equal(writes.at(-1).correction,'수정 내용');
    await click('전사를 외부 AI에 보내고 새 제안 요청');
    await page.waitForFunction(()=>document.querySelector('.ai-review details')?.open===false);
    assert.equal(writes.length,count+2);
    assert.equal(writes.at(-1).correction,'수정 내용');
    assert.equal(await page.evaluate(()=>Object.keys(localStorage).length+Object.keys(sessionStorage).length),0);

    state.job=null;
    const prior=writes.length;
    await page.evaluate(()=>window.openMeeting());
    await page.locator('[data-view="회의록"]').first().click();
    await page.locator('[data-view="AI"]').click();
    const jump='AI 없이 회의 준비 문서로 이동';
    await page.getByLabel(/원문 · 정리/).fill('이동 후에도 남는 글');
    await button(jump).click();
    await page.waitForFunction(()=>document.activeElement?.textContent==='회의 준비 문서');
    assert.ok(await button('회의 문서 만들기').isVisible());
    await page.locator('[data-view="AI"]').click();
    assert.equal(await page.getByLabel(/원문 · 정리/).inputValue(),'이동 후에도 남는 글');
    await page.setViewportSize({width:1280,height:850});
    await button('발표 자료').click();
    await button(jump).click();
    await page.waitForFunction(()=>document.activeElement?.textContent==='회의 준비 문서');
    assert.ok(await button('발표자료 인터뷰').isVisible());
    assert.equal(writes.length,prior);
    return {invalid:5,step:true,stale:true,denied:5,reconnect:true,failedRetry:true,explicit:true,
      audioMarker:true,transcript:true,meetingLinks:2};
  } finally { await close(); }
}

async function duplicateDraft(browser,before) {
  const {state,page,writes,button,close}=await fixture(browser,before);
  try {
    state.checkCompact=!before;
    state.input='합성 원문';
    state.expected='합성 제안';
    await page.evaluate(()=>window.openHistory());
    const original=page.getByLabel(/원문 · 정리/);
    const consent=page.getByRole('checkbox',{name:/외부 AI 처리/});
    const submit=async()=>{
      await button('새 초안').click();
      await consent.check();
      await button('초안 요청').click();
    };
    const review=()=>button('사용한 원본 보기').waitFor();
    await original.fill(state.input);
    await submit();
    await review();
    assert.equal(writes.length,1);
    await submit();
    if(!before) {
      await button('이전 작업 확인').click();
      assert.equal(writes.length,1);
    }
    await review();
    const repeated={posts:writes.length,reads:state.details};
    assert.deepEqual(repeated,before?{posts:2,reads:0}:{posts:1,reads:1});
    if(!before) {
      await submit();
      await button('동의하고 새 초안 요청').click();
      await review();
      assert.equal(writes.length,2);
      await button('새 초안').click();
      state.input='수정된 원문';
      await original.fill(state.input);
      await submit();
      await review();
      assert.equal(writes.length,3);
      assert.ok(writes.every(w=>w.compact));
      await submit();
      state.mode=403;
      await button('이전 작업 확인').click();
      await button('결과 검토').waitFor({state:'detached'});
      assert.equal(writes.length,3);
      assert.equal(await page.evaluate(()=>Object.keys(localStorage).length+Object.keys(sessionStorage).length),0);
    }
    return repeated;
  } finally { await close(); }
}

const browser=await chromium.launch({channel:process.argv[3] ?? 'chrome',headless:true});
try {
  if(process.argv.includes('--drafts-only')){
    const checkout=process.argv[process.argv.indexOf('--drafts-only')+1];
    const before=checkout?await duplicateDraft(browser,checkout):null;
    const after=await duplicateDraft(browser,false);
    console.log(JSON.stringify({before,after,explicit:true,edit:true,denied:true,provider:'mock',production:'unassessed'}));
  } else {
    const before=process.argv.includes('--checks-only')?null:await compare(browser,true);
    const after=process.argv.includes('--checks-only')?null:await compare(browser,false);
    const checks=await boundaries(browser);
    console.log(JSON.stringify({baseline,before,after,checks,provider:'mock',production:'unassessed'}));
  }
} finally { await browser.close(); }
