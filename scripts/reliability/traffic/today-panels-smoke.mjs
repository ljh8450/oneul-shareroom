// Node 24, local Chrome, npm run build in frontend. Intercept all API calls.
import assert from 'node:assert/strict';
import {resolve,sep} from 'node:path';
import {pathToFileURL} from 'node:url';
import {setTimeout as wait} from 'node:timers/promises';
const {chromium}=await import(pathToFileURL(resolve(process.argv[2] || process.env.SHAREROOM_PLAYWRIGHT_MODULE)));
const browser=await chromium.launch({channel:'chrome',headless:true});
const root=resolve('frontend/dist');
const origin='https://today.invalid';
const me='/api/me', bundle='/api/today/panels';
const date='2026-12-25';
const previous='2026-12-18';
const actor='11111111-1111-4111-8111-111111111111';
const other='22222222-2222-4222-8222-222222222222';
const paths={badge:'/api/inbox/unread-count',stages:'/api/today/live-stages',
  routine:'/api/planner/days/'+date+'/routine',reflection:'/api/planner/reflections/'+date+'/candidates',
  week:'/api/planner/weeks/'+date,targets:'/api/ai/planner-targets',jobs:'/api/ai/jobs',files:'/api/files'};
const week=day=>({days:[{date:day,planned:8,completed:4,routineCompleted:3}]});
async function run(mode) {
  const reauthenticated = mode === '401-recover';
  let denied = false;
  let confirmed = false;
  const page=await browser.newPage({viewport:{width:mode==='mobile'?390:1280,height:850},serviceWorkers:'block'});
  page.setDefaultTimeout(4000);
  await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
  const errors=[],calls=[];
  let timerReads=0;
  const gate=Promise.withResolvers();
  let viewer=actor;
  const account=()=>({id:viewer,displayName:'시험',today:date,timeZone:'Asia/Seoul'});
  const day=()=>({date,timeZone:'Asia/Seoul',meetings:[],events:[],tasks:[],unplannedTasks:[],progress:{total:0,done:0}});
  const fields=()=>({viewer,date,
    badge:{viewer,notices:viewer===actor?3:8,interactions:1},
    stages:{items:[{teamId:viewer,meetingId:viewer,title:'진행 발표',stage:{title:'슬라이드',slideIndex:1,slideCount:2}}]},
    routine:{date,entries:[],templateId:null,templates:mode==='default'?[{id:'t',title:'기본',items:[],isDefault:true,version:1}]:[]},
    reflection:{reflection:null,candidates:[]},week:week(date),targets:[],
    jobs:[{id:viewer,kind:'PERSONAL_PLAN',status:'PENDING'}],files:{items:[],nextCursor:null}});
  page.on('pageerror',e=>errors.push(e.message));
  if(mode==='midnight') await page.clock.setFixedTime(new Date('2026-12-25T14:59:59Z'));
  await page.route('**/*',async route=>{
    const req=route.request();
    const {origin:host,pathname:path,searchParams}=new URL(req.url());
    if(host!==origin)return route.abort();
    if(!path.startsWith('/api/')){
      const file=resolve(root,/^\/(assets|icons)\//.test(path)?path.slice(1):'index.html');
      assert.ok(file.startsWith(root+sep));
      return route.fulfill({path:file});
    }
    const headers=req.headers();
    const json=(body,status=200,headers={})=>route.fulfill({status,json:body,headers});
    // The visible focus timer has its own account-bound endpoint, outside the panel bundle.
    if(path==='/api/study/me') {
      assert.equal(req.method(),'GET');
      assert.ok([actor,other].includes(headers['x-expected-account']));
      timerReads++;
      return json({date,now:date+'T12:00:00+09:00',goal:{daily:60,minutes:{},version:1},
        week:Array(7).fill(0),focusSeconds:0,taskSeconds:{},session:null});
    }
    calls.push(path);
    if (reauthenticated && denied && !confirmed && path !== me) errors.push('Read before session recovery: '+path);
    if(path===me) {
      if(headers['x-include-today']==='1')
        return json({account:account(),viewer,day:day()},200,mode==='old'?{}:{'X-Today-Panels':'1'});
      if(mode==='401' || (reauthenticated && calls.filter(p=>p===me).length === 2))return json({},401);
      if(reauthenticated && denied) { await wait(120); confirmed=true; }
      return json(account());
    }
    if(path==='/api/today')return json(day());
    if(path===bundle) {
      assert.equal(headers['x-expected-account'],actor);
      assert.equal(req.method(),'GET');
      assert.equal(searchParams.toString(),'date='+date);
      const result=fields();
      if(['cancel','switch','midnight','resume'].includes(mode))await gate.promise;
      if(reauthenticated && !denied) { denied=true; return json({},401); }
      if(['403','404','503','401','429'].includes(mode))return json({},Number(mode));
      if(mode==='wrong-viewer')result.viewer=other;
      if(mode==='wrong-badge')result.badge.viewer=other;
      if(mode==='wrong-date')result.date=previous;
      return json(result);
    }
    if(path==='/api/csrf')return json({token:'local',headerName:'X-CSRF-TOKEN',viewer});
    if(path===paths.routine && req.method()==='PUT') {
      assert.equal(mode,'default');
      assert.equal(headers['x-expected-account'],actor);
      assert.equal(headers['x-csrf-token'],'local');
      assert.deepEqual(req.postDataJSON(),{templateId:null});
      return json({date,templateId:'t',entries:[{id:'e',title:'기본 선택',status:'PENDING',position:1,version:1}]});
    }
    assert.equal(req.method(),'GET');
    if(path==='/api/planner/weeks/'+previous)return json(week(previous));
    const key=Object.keys(paths).find(key=>paths[key]===path);
    if(!key) {errors.push(path);return json({},404);}
    if(key==='routine') assert.equal(searchParams.get('includeTemplates'),'1');
    return json(fields()[key]);
  });
  try {
    await page.goto(origin+(mode==='root'?'/':'/today'));
    const weekly=page.locator('.weekly-stats');
    const badge=n=>page.locator('#inbox-unread').filter({hasText:String(n)}).waitFor({state:'attached'});
    const back=()=>page.getByRole('button',{name:'이전 주'}).click();
    if(['cancel','switch','midnight','resume'].includes(mode)){
      await weekly.waitFor({state:'attached'});
      assert.deepEqual(calls,[me,bundle]);
      if(mode==='cancel'){
        await back();
        await weekly.locator('time[datetime="'+previous+'"]').waitFor();
      } else if(mode==='switch'){
        viewer=other;
        await page.evaluate(()=>dispatchEvent(new StorageEvent('storage',{key:'shareroom:session-changed'})));
        await badge(9);
      } else if(mode==='resume'){
        for (const hidden of [true,false]) {
          await page.evaluate(hidden=>{
            Object.defineProperty(document,'hidden',{configurable:true,value:hidden});
            Object.defineProperty(document,'visibilityState',{configurable:true,value:hidden?'hidden':'visible'});
            document.dispatchEvent(new Event('visibilitychange'));
          },hidden);
          await wait(75);
        }
      } else await page.clock.setFixedTime(new Date('2026-12-25T15:00:01Z'));
      gate.resolve();
    }
    if(['wrong-viewer','wrong-badge','wrong-date','403','429','midnight'].includes(mode)) {
      await weekly.locator('[role=alert]').waitFor({state:'attached'});
      assert.equal(await page.locator('#inbox-unread').count(),0);
      assert.deepEqual(calls,[me,bundle]);
    } else if(mode==='401'){
      await page.locator('.auth-layout').waitFor();
      assert.deepEqual(calls,[me,bundle,me,me]);
    } else {
      await badge(mode==='switch'?9:4);
      await page.getByText('진행 발표',{exact:true}).waitFor({state:'attached'});
      await page.getByText('첨부한 파일이 없어요.',{exact:true}).waitFor({state:'attached'});
      if(mode==='default')await page.getByText('기본 선택',{exact:true}).first().waitFor({state:'attached'});
      else await page.getByText('이 날짜에 준비된 루틴이 없어요.',{exact:true}).waitFor({state:'attached'});
      await wait(100);
      if(mode!=='mobile')await page.getByText('요청 기록 1',{exact:true}).waitFor({state:'attached'});
      if(mode==='new'||mode==='root'){
        assert.deepEqual(calls,[me,bundle]);
        if(mode==='new'){
          await back();
          await weekly.locator('time[datetime="'+previous+'"]').waitFor();
          await page.getByRole('button',{name:'선택한 주로'}).click();
          await weekly.locator('time[datetime="'+date+'"]').waitFor();
          assert.deepEqual(calls.slice(2),['/api/planner/weeks/'+previous,paths.week]);
          const resume = page.waitForResponse(r=>new URL(r.url()).pathname===paths.week);
          await page.evaluate(()=>document.dispatchEvent(new Event('visibilitychange')));
          await resume;
          assert.equal(calls.filter(p=>p===bundle).length,1);
          assert.ok(calls.slice(4).includes(me)&&calls.slice(4).includes('/api/today'));
        }
      } else if(reauthenticated) {
        assert.deepEqual(calls.slice(0,4),[me,bundle,me,me]);
        assert.ok(denied && confirmed && calls.includes(paths.week) && calls.includes(paths.jobs));
      } else if(mode==='cancel') {
        assert.deepEqual(calls,[me,bundle,'/api/planner/weeks/'+previous]);
        assert.equal(await weekly.locator('time[datetime="'+previous+'"]').count(),1);
      } else if(mode==='resume'){
        assert.equal(calls.filter(p=>p===bundle).length,1);
        assert.ok(calls.slice(2).includes(me)&&calls.slice(2).includes(paths.jobs)&&calls.slice(2).includes(paths.targets));
      } else if(mode==='switch'){
        await badge(9);
        assert.equal(calls.filter(p=>p===bundle).length,1);
        assert.ok(calls.slice(2).includes(paths.badge));
      } else if(mode==='default')assert.deepEqual(calls,[me,bundle,'/api/csrf',paths.routine]);
      else if(mode==='mobile'){
        assert.ok(!calls.includes(bundle)&&!calls.includes(paths.jobs)&&!calls.includes(paths.targets));
      } else {
        const expected=[me,...Object.values(paths)];
        if(mode!=='old') expected.push(bundle);
        assert.deepEqual(calls.slice().sort(),expected.sort());
      }
    }
    assert.deepEqual(errors,[]);
    if(mode==='root') assert.equal(timerReads,1);
    console.log('PASS',mode,JSON.stringify(calls),{timerReads});
  } catch (error) {
    console.log('FAIL',mode,JSON.stringify(calls),errors);
    throw error;
  } finally {gate.resolve();await page.close();}
}
try {
  for(const mode of process.argv.slice(3).length ? process.argv.slice(3) :
    ['root','new','old','404','503','cancel','switch','resume','default','403','429','401','401-recover','wrong-viewer','wrong-badge','wrong-date','midnight','mobile'])
    await run(mode);
} finally {await browser.close();}
