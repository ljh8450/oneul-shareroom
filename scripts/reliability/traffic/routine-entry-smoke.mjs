// From the repository root with Node 24, local Chrome and Playwright Core.
// Bundle only the production routine panel in memory. No API leaves the page.
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { build } from '../../../frontend/node_modules/vite/dist/node/index.js';

const {chromium} = await import(pathToFileURL(resolve(process.argv[2] || process.env.SHAREROOM_PLAYWRIGHT_MODULE)));
const root=resolve('frontend');
const entry=resolve(root,'src/routine-entry-fixture.tsx').replaceAll('\\','/');
const bundle=await build({
  root,configFile:false,publicDir:false,logLevel:'error',
  plugins:[{
    name:'routine-fixture',enforce:'pre',
    resolveId(id){ if(id.endsWith('routine-entry-fixture.tsx')) return entry; },
    load(id){ if(id===entry) return [
      'import {createRoot} from "react-dom/client";',
      'import {RoutinePanel} from "./features/today/RoutinePanel";',
      'import {getRoutineWithTemplates} from "./features/today/routineApi";',
      'const root=createRoot(document.querySelector("main"));',
      'const checkSession=()=>window.rechecks++;',
      'window.read=getRoutineWithTemplates;',
      'window.show=({actor,date,editable,revision})=>root.render(<RoutinePanel accountId={actor} date={date}',
      '  editable={editable} dataRevision={revision} checkSession={checkSession} onChange={()=>{}}/>);',
    ].join('\n'); },
  }],
  define:{'process.env.NODE_ENV':'"production"'},
  build:{write:false,lib:{entry,formats:['iife'],name:'fixture'}},
});
const code=[bundle].flat()[0].output.find(asset=>asset.type==='chunk').code;
const browser=await chromium.launch({channel:'chrome',headless:true});
try {
  const page=await browser.newPage({serviceWorkers:'block'});
  page.setDefaultTimeout(5000);
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.route('**/*',route=>{
    const url=new URL(route.request().url());
    if(url.origin!=='https://routine.invalid') {errors.push('external');return route.abort();}
    if(url.pathname==='/') return route.fulfill({contentType:'text/html',body:
      '<!doctype html><meta charset="utf-8"><main></main><script src="/app.js"></script>'});
    if(url.pathname==='/app.js') return route.fulfill({contentType:'text/javascript',body:code});
    return route.abort();
  });
  await page.addInitScript(()=>{
    window.rechecks=0;
    window.calls=[];
    window.held=[];
    window.aborted=0;
    window.fetch=async (path,opts={})=>{
      const actor=new Headers(opts.headers).get('X-Expected-Account');
      const mode=window.mode, method=opts.method||'GET';
      const reply=(data,status=200)=>new Response(JSON.stringify(data),{status});
      if(path==='/api/csrf') return reply({headerName:'X-CSRF-TOKEN',token:'fixture',viewer:window.actor});
      if (!actor || opts.credentials!=='same-origin' || opts.cache!=='no-store' || !opts.signal)
        throw Error('Unscoped routine request');
      const template={id:'t-'+actor,title:'양식 '+actor,isDefault:true,items:[],version:1};
      const legacy=path==='/api/planner/routine-templates';
      const day=path.split('/')[4];
      const item={id:'item',title:actor+' '+day,position:0,status:'PENDING',version:1};
      const stored={date:day,templateId:template.id,entries:[item]};
      const current={date:day,templateId:null,entries:[]};
      calls.push({actor,method,path});
      if(method==='PUT') {
        if(path!=='/api/planner/days/'+day+'/routine' || opts.body!=='{"templateId":null}' ||
            new Headers(opts.headers).get('X-CSRF-TOKEN')!=='fixture') throw Error('changed default preparation');
        return reply(stored);
      }
      if(mode==='delay-day'&&!legacy || mode==='delay-templates'&&legacy || mode==='delay-new'&&!legacy) {
        const pending=Promise.withResolvers();
        held.push(pending.resolve);
        opts.signal.addEventListener('abort',()=>window.aborted++,{once:true});
        await pending.promise; // Return even after abort to exercise the late-response guard.
      }
      if(legacy) return mode==='old-fail'?reply({},503):reply({items:[template]});
      if(path!=='/api/planner/days/'+day+'/routine?includeTemplates=1') throw Error('unexpected day URL');
      if(mode==='denied') return reply({},401);
      if(mode==='fail') return reply({},503);
      if(mode==='null') return reply({...current,templates:null});
      if(mode==='wrong-day') return reply({...current,date:'1999-01-01',templates:[template]});
      if(mode==='empty') return reply({...current,templates:[]});
      if(mode==='old'||mode==='old-fail'||mode==='delay-day'||mode==='delay-templates') return reply(current);
      return reply({...((mode==='default'||mode==='delay-new')?current:stored),templates:[template]});
    };
  });
  await page.goto('https://routine.invalid/');
  const day='2028-02-29';
  let revision=0;
  const show=(mode,actor='A',date=day,editable=true)=>page.evaluate(args=>{
    window.mode=args.mode;window.actor=args.actor;window.calls=[];window.show(args);
  },{mode,actor,date,editable,revision:++revision});
  const settled=()=>page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(()=>resolve()))));
  const wait=async (n)=>{
    await page.waitForFunction(n=>calls.length>=n,n);
    await settled();
  };
  const calls=()=>page.evaluate(()=>calls.map(r=>[r.actor,r.method,r.path.endsWith('routine-templates')?'templates':'day']));
  const row=(actor,date=day)=>page.getByText(actor+' '+date,{exact:true});
  const empty=page.getByText('이 날짜에 준비된 루틴이 없어요.',{exact:true});
  const failed=page.getByText('루틴을 불러오지 못했어요.',{exact:true});
  const get=['A','GET','day'], templates=['A','GET','templates'], put=['A','PUT','day'];
  await show('new');
  await row('A').waitFor();
  assert.deepEqual(await calls(),[get]);
  await show('empty');
  await empty.waitFor();
  assert.deepEqual(await calls(),[get]);
  await show('default');
  await row('A').waitFor();
  assert.deepEqual(await calls(),[get,put]);
  await show('old');
  await wait(3);
  assert.deepEqual(await calls(),[get,templates,put]);
  await show('default','A','2028-02-28',false);
  await empty.waitFor();
  assert.deepEqual(await calls(),[get]);
  console.log('PASS current, empty and read-only 1 GET; default 1 PUT, legacy 2 GET + 1 PUT');
  for(const mode of ['null','wrong-day','fail','old-fail','denied']) {
    await show(mode);
    await wait(mode==='old-fail'?2:1);
    await failed.waitFor();
    assert.deepEqual(await calls(),mode==='old-fail'?[get,templates]:[get]);
  }
  assert.equal(await page.evaluate(()=>window.rechecks),1);
  await page.evaluate(()=>{window.mode='new';});
  await page.getByRole('button',{name:'루틴 다시 불러오기'}).click();
  await row('A').waitFor();
  assert.deepEqual(await calls(),[get,get]);
  console.log('PASS malformed array/day, 503/401 and legacy failure no retries; manual recovery and session check');
  await page.getByRole('button',{name:'루틴 만들기'}).click();
  await page.getByLabel('루틴 이름').fill('A 전용');
  await show('delay-day','B');
  await page.waitForFunction(()=>held.length===1);
  assert.equal(await row('A').count(),0);
  assert.equal(await page.getByLabel('루틴 이름').count(),0);
  for(const [mode,actor,date] of [['delay-templates','B','2028-03-01'],['delay-new','A',day],['new','C',day]]) {
    await show(mode,actor,date);
    await wait(mode==='delay-templates'?2:1);
    await page.evaluate(()=>held.shift()());
    await settled();
    const expected=[[actor,'GET','day']];
    if(mode==='delay-templates') expected.push([actor,'GET','templates']);
    assert.deepEqual(await calls(),expected);
  }
  await row('C').waitFor();
  assert.equal(await page.evaluate(()=>aborted),3);
  console.log('PASS actor/day isolation, stale combined and legacy responses aborted=3, stale PUT=0');
  const count=await page.evaluate(async date=>{
    window.calls=[];
    const results=await Promise.all(Array.from({length:100},(_,i)=>window.read(date,'actor'+i,new AbortController().signal)));
    if(!results.every(({templates,day},i)=>templates[0].id==='t-actor'+i && day.templateId===templates[0].id))
      throw Error('mixed viewers');
    return {gets:calls.length,owners:new Set(calls.map(c=>c.actor)).size};
  },day);
  assert.deepEqual(count,{gets:100,owners:100});
  assert.deepEqual(errors,[]);
  console.log('PASS 100 concurrent synthetic reads, 100 owners, 100 GET, 0 legacy lookups, 0 external calls');
} finally { await browser.close(); }
