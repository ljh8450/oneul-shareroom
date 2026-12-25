// Node 24 + local Chrome. No server or account. Pass the Playwright entry, dist, and optionally "before".
import assert from 'node:assert/strict';
import {resolve,sep} from 'node:path';
import {pathToFileURL} from 'node:url';
import {setTimeout as wait} from 'node:timers/promises';
const {chromium}=await import(pathToFileURL(resolve(process.argv[2] || process.env.SHAREROOM_PLAYWRIGHT_MODULE)));
const root=resolve(process.argv[3]||'frontend/dist');
const before=process.argv[4]==='before';
const browser=await chromium.launch({channel:'chrome',headless:true});
const origin='https://tasks.invalid', date='2026-12-26', next='2026-12-27';
const actor='11111111-1111-4111-8111-111111111111',other='22222222-2222-4222-8222-222222222222';
const tasks='/api/planner/tasks', today='/api/today';
const routes={routine:'/api/planner/days/'+date+'/routine',reflection:'/api/planner/reflections/'+date+'/candidates',
  week:'/api/planner/weeks/'+date,targets:'/api/ai/planner-targets',jobs:'/api/ai/jobs',files:'/api/files',
  stages:'/api/today/live-stages',badge:'/api/inbox/unread-count'};
const item=(i,title)=>({id:'10000000-0000-4000-8000-'+String(i).padStart(12,'0'),title,version:1,completedAt:null,
  plannedDate:null,memo:null,dueAt:null,capturedDate:null,source:null});
const title='전송량 측정';
async function run(mode){
  const page=await browser.newPage({viewport:{width:1280,height:900},serviceWorkers:'block'});
  page.setDefaultTimeout(12000);
  await page.clock.setFixedTime(new Date('2026-12-26T01:00:00Z'));
  await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
  const errors=[],calls=[],keys=[],gate=Promise.withResolvers(),checking=Promise.withResolvers();
  const full=mode==='cursor'||mode==='limit';
  const entries=Array.from({length:full?20:4},(_,i)=>item(i,'기존 '+i));
  entries.at(-1).completedAt='2026-12-25T00:00:00Z';
  if(mode==='delayed')entries.length=0;
  let viewer=actor, saved, cursor=mode==='cursor'?'old':null;
  const day=()=>({date,timeZone:'Asia/Seoul',meetings:[],events:[],
    tasks:saved?.plannedDate===date?[saved]:[],unplannedTasks:viewer===actor?entries:[],unplannedNextCursor:cursor,
    progress:{total:saved?.plannedDate===date?1:0,done:0}});
  const fields=()=>({date,viewer,stages:{items:[]},badge:{viewer,notices:0,interactions:0},
    routine:{date,entries:[],templates:[],templateId:null},targets:[],jobs:[],files:{items:[],nextCursor:null},
    reflection:{reflection:null,candidates:day().tasks},week:{days:[{date,planned:saved?.plannedDate?1:0,completed:0,routineCompleted:0}]}});
  page.on('pageerror',e=>errors.push(e.message));
  await page.route('**/*',async route=>{
    const req=route.request(),{origin:host,pathname:path,searchParams}=new URL(req.url());
    if(host!==origin)return route.abort();
    if(!path.startsWith('/api/')){
      const file=resolve(root,/^\/(assets|icons)\//.test(path)?path.slice(1):'index.html');
      assert.ok(file.startsWith(root+sep));
      return route.fulfill({path:file});
    }
    const method=req.method(),headers=req.headers();
    const respond=(json,status=200,headers={})=>{
      calls.push({path,method,status,bytes:Buffer.byteLength(JSON.stringify(json))});
      return route.fulfill({json,status,headers});
    };
    if(path==='/api/me'){
      const account={id:viewer,displayName:viewer===actor?'시험':'교체',today:date,timeZone:'Asia/Seoul'};
      return headers['x-include-today']==='1'?respond({account,viewer,day:day()},200,{'X-Today-Panels':'1'}):respond(account);
    }
    if(path===today+'/panels')return respond(fields());
    if(path===today)return respond(day());
    if(path===today+'/unplanned'){
      if(!before)assert.equal(headers['x-expected-account'],actor);
      if(!searchParams.has('cursor')){
        checking.resolve();
        if(mode==='verify-switch'){viewer=other;return respond({code:'AUTH_REQUIRED'},401);}
        if(mode==='page-error')return respond({code:'UNAVAILABLE'},503);
        const snapshot=structuredClone(entries);
        if(['delayed','supersede'].includes(mode))await gate.promise;
        if(mode==='delayed')snapshot.unshift(item(86,'다른 탭에서 먼저 생성'));
        return respond({items:snapshot,nextCursor:null});
      }
      assert.equal(searchParams.get('cursor'),'new');
      return respond({items:[saved],nextCursor:null});
    }
    if(path==='/api/csrf')return respond({viewer,token:'fake',headerName:'X-CSRF-TOKEN'});
    if(path===tasks&&method==='POST'){
      assert.equal(headers['x-expected-account'],actor);
      assert.equal(headers['x-csrf-token'],'fake');
      keys.push(headers['idempotency-key']);assert.ok(keys.at(-1));
      if(mode==='switch'){viewer=other;return respond({code:'AUTH_REQUIRED'},401);}
      if(mode==='retry'&&keys.length===1)return respond({code:'UNAVAILABLE'},503);
      saved={...item(77,title),...req.postDataJSON()};
      if(!saved.plannedDate){
        if(full)cursor='new';
        else entries.splice(entries.length-1,0,saved);
      }
      return respond(saved,mode==='retry'?200:201);
    }
    if(path===tasks+'/'+entries[0].id){
      if(method==='GET')return respond({...entries[0],title:'서버 변경',version:2});
      if(method==='PUT'){
        assert.equal(headers['x-expected-account'],actor);
        const input=req.postDataJSON();
        if(mode==='conflict'&&input.expectedVersion===1)return respond({code:'VERSION_CONFLICT'},409);
        assert.equal(input.expectedVersion,mode==='conflict'?2:1);
        saved=entries[0]={...entries[0],title:input.title,version:input.expectedVersion+1};
        return respond(saved);
      }
    }
    const key=Object.keys(routes).find(k=>routes[k]===path);
    if(key&&method==='GET')return respond(fields()[key]);
    errors.push(method+' '+path);return respond({},404);
  });
  try{
    await page.goto(origin+'/today');
    const button=(name,where=page)=>where.getByRole('button',{name,exact:true});
    const editing=['edit','conflict'].includes(mode);
    await page.locator('.weekly-stats time').waitFor({state:'attached'});
    await button(editing?'기존 0 편집':'할 일 추가',page.locator('.today-tasks')).click();
    const editor=page.locator('.planner-editor');
    await editor.getByLabel('할 일 제목').fill(title);
    if(!editing&&mode!=='dated')await button(mode==='next'?'내일':'날짜 미정',editor).click();
    await wait(120);
    calls.length=0;
    await button('저장',editor).click();
    if(mode==='switch'||mode==='verify-switch'){
      await page.locator('#task-'+entries[0].id).waitFor({state:'detached'});
      await wait(250);
      assert.equal(keys.length,1);assert.equal(await page.getByText(title,{exact:true}).count(),0);
      if(mode==='verify-switch')assert.ok(calls.some(c=>c.path===today+'/unplanned'&&c.status===401));
    }else{
      if(mode==='retry'){
        await editor.locator('[role=alert]').waitFor();
        assert.equal(await page.locator('.planner-notice').count(),0);
        await button('저장',editor).click();
      }
      if(mode==='conflict'){
        await editor.getByText('서버 변경',{exact:true}).waitFor();
        await button('내 변경 이어서 편집',editor).click();
        await button('저장',editor).click();
      }
      await page.locator('.planner-notice').waitFor();
      if(mode==='page-error'){
        await button('오늘 다시 불러오기').click();
        assert.equal(keys.length,1);
      }
      if(['delayed','supersede'].includes(mode)){
        // The successful POST is visible before the delayed page confirms server order.
        await page.locator('#task-'+saved.id+' h3').waitFor();
        assert.equal(await Promise.race([checking.promise.then(()=>true),wait(3000,false)]),true);
        if(mode==='supersede'){
          entries[0]={...entries[0],title:'더 최신 조회',version:2};
          await page.evaluate(()=>dispatchEvent(new StorageEvent('storage',{key:'shareroom:session-changed'})));
          await page.locator('.planner-subsection h3').filter({hasText:'더 최신 조회'}).waitFor();
        }
        gate.resolve();
        if(mode==='delayed')await page.locator('.planner-subsection h3').filter({hasText:'다른 탭에서 먼저 생성'}).waitFor();
      }
      await wait(300);
      if(mode==='retry')assert.deepEqual(keys,[keys[0],keys[0]]);
      if(mode==='next')await page.locator('.planner-notice').getByText(next).waitFor();
      else if(!full){
        const row=page.locator('#task-'+saved.id);
        await row.locator('h3').getByText(title,{exact:true}).waitFor();
        assert.equal(await row.count(),1);
        if(mode==='supersede')assert.equal(await page.locator('.planner-subsection h3').first().textContent(),'더 최신 조회');
        if(mode==='delayed')assert.deepEqual(await page.locator('.planner-subsection article h3').allTextContents(),
          ['다른 탭에서 먼저 생성',title]);
        if(mode==='unplanned'){
          assert.deepEqual(await page.locator('.planner-subsection article h3').allTextContents(),entries.map(t=>t.title));
          await page.locator('.ai-targets label').filter({hasText:title}).waitFor({state:'attached'});
          await button('저장한 할 일 보기').click();
          await page.waitForFunction(id=>document.activeElement.id===id,'task-'+saved.id);
        }
      }
      if(mode==='dated'||mode==='next')await page.locator('.weekly-stats dd').first().getByText('1건').waitFor();
    }
    const after=calls.filter(c=>c.path!=='/api/csrf');
    if(!before&&!['switch','verify-switch','supersede','page-error'].includes(mode)){
      assert.ok(!after.some(c=>[routes.targets,routes.jobs,routes.files].includes(c.path)));
      assert.equal(after.some(c=>c.path===today),!['unplanned','delayed'].includes(mode));
      for(const key of ['reflection','week'])
        assert.equal(after.some(c=>c.path===routes[key]),!['unplanned','delayed','limit','cursor'].includes(mode));
      if(['unplanned','delayed'].includes(mode))assert.deepEqual(after.map(c=>c.path),[tasks,today+'/unplanned']);
    }
    const results=[...calls];
    if(full){
      await button('날짜 미정 할 일 더 보기').click();
      await page.locator('#task-'+saved.id+' h3').waitFor();
    }
    assert.deepEqual(errors,[]);
    return {mode,requests:results.length,withoutCsrf:after.length,rawJson:results.reduce((a,c)=>a+c.bytes,0),calls:results};
  }catch(e){console.error(mode,calls,errors);throw e;}
  finally{gate.resolve();await page.close();}
}
try{
  const results=[];
  const cases=['unplanned','dated','next','edit','conflict','retry','limit','cursor','switch'];
  if(!before)cases.push('delayed','page-error','verify-switch','supersede');
  for(const mode of cases)results.push(await run(mode));
  console.log(JSON.stringify({before,unit:'mock JSON response bytes, no transport headers or compression',results},null,2));
}finally{await browser.close();}
