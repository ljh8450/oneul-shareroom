import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { mkdir } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(process.argv[2]));
const output = resolve(process.argv[3]);
const before = process.argv.includes('--before');
const dist = resolve('frontend/dist');
await mkdir(output, { recursive:true });
const browser = await chromium.launch({channel:'chrome'});
const now = Date.parse('2026-12-14T15:00:12+09:00');
const ago = n => new Date(now-n*60000).toISOString();
const me = {id:'qa', displayName:'운영 담당자', operator:true, incidentOperator:true, master:true, aiUsage:true,
  timeZone:'Asia/Seoul', today:'2026-12-14'};
const queue = (count, age, oldestId) => ({count, oldestAt:ago(age), oldestId});
const messages = ['휴대폰에 일정 변경 알림이 오지 않아요', '구글 로그인 후 다시 로그인 화면이 보여요', '스터디 초대 링크가 열리지 않아요', '다음 주 일정을 변경하고 싶어요'];
const tickets = messages.map((title,i)=>({id:'t'+i, title, teamId:i===1 ? null:'t', category:['PUSH_MISSING','OTHER','ACCESS','SCHEDULE'][i],
  status:['OPEN','OPEN','IN_PROGRESS','CLOSED'][i], createdAt:ago(89-i*20), body:i===1?'구글 계정을 선택했는데 다시 로그인 화면으로 돌아왔어요.':'알림함에는 새 일정이 있는데 휴대폰에서는 알림을 받지 못했어요.', replies:[]}));
const delivery = {state:'FAILED', attempts:2, lastErrorCode:'HTTP_503', subscriptionState:'ACTIVE', dueAt:ago(11), retryable:true};
const run={id:'r1',kind:'MEETING_REMINDER',status:'REVIEW_OPERATOR',delivery,updatedAt:ago(8),attempts:2};
const stats = { viewerId:'qa', asOf:ago(0), unanswered:queue(2,89,'t0'), failedDeliveries:queue(1,11,'r1'),
  activeIncidents:queue(1,7,'i1'), ai:{ failed:0, limited:1, calls:39, dailyLimit:100,day:'2026-12-14' },
  automation:{serviceWide:true,pending:14,overdue:2,sending:3,unknown:1,failed:1},
  traffic:{ startedAt:ago(95), minutes:Array.from({length:60},(_,i)=>({
    at:ago(59-i),requests:8+(i*23)%36 + (i===51 ? 78 : 0),clientErrors:i%3,serverErrors:i===51 ? 7 : 0,totalMillis:4200
  })) }};
const btn=(p,name)=>p.getByRole('button',{name,exact:true});
try {
  for (const width of [1440,1024,768,640,390,360,320]) {
    let incoming=false;
    const arrival={...tickets[1],id:'t4',createdAt:ago(0),title:'새 문의 · '+ '초대링크가열리지않아요'.repeat(10)};
    const height=width>=1024 ? 900:844;
    const page=await browser.newPage({viewport:{width,height},hasTouch:width<=640,serviceWorkers:'block'});
    page.setDefaultTimeout(6000);
    const errors=[];
    page.on('pageerror',e=>errors.push(e.message));
    let summary=stats,fail=false,reads=0;
    await page.route('**/*',route=>{
      const u = new URL(route.request().url()), path=u.pathname;
      if(u.hostname!=='qa.invalid')return route.abort();
      if(route.request().isNavigationRequest()||path.startsWith('/assets/'))
        return route.fulfill({path:resolve(dist,path.startsWith('/assets/')?path.slice(1):'index.html')});
      const json=value=>route.fulfill({json:value});
      if(path==='/api/me')return json(me);
      if(path==='/api/operator/overview') {
        reads++;
        return fail ? route.fulfill({status:503,json:{code:'SERVER_ERROR'}}):json(summary);
      }
      if(path==='/api/operator/tickets')return json({items:(incoming?[arrival,...tickets]:tickets).filter(t=>['status','category','scope'].every(k=>
        !u.searchParams.get(k)||u.searchParams.get(k)===(k==='scope'?(t.teamId?'TEAM':'GENERAL'):t[k]))),nextCursor:null});
      if(path.endsWith('/timeline'))return json({items:[],deliveries:[delivery]});
      if(path.endsWith('/incidents'))return json({items:[],nextCursor:null});
      if(path.startsWith('/api/operator/tickets/t'))return json(tickets.find(t=>path.endsWith('/'+t.id)));
      if(path==='/api/operator/runs')return json({items:u.searchParams.get('status')==='WAITING_LEADER'?[]:[run],nextCursor:null});
      if(path==='/api/operator/runs/r1')return json({run,events:[]});
      return json({items:[],nextCursor:null});
    });
    async function check(name) {
      const overflow=await page.evaluate(()=>document.documentElement.scrollWidth-innerWidth);
      assert.ok(overflow<=1,name+' '+width+' overflow '+overflow);
      if(width===390 && name==='overview')
        await page.screenshot({path:resolve(output,'mobile-first.png')});
      await page.screenshot({path:resolve(output,name+'-'+width+'.png'),fullPage:true});
    }
    try {
      if(!before && width===390)await page.clock.install();
      await page.goto('https://qa.invalid/operations');
      await btn(page,'가장 오래된 문의 열기').waitFor();
      await check('overview');
      if(!before) {
        const grid=await page.locator('.operations-overview-card').evaluateAll(nodes=>nodes.map(n=>n.getBoundingClientRect()));
        if(width>=360)assert.equal(grid[0].top,grid[1].top,'show two priority queues in first row');
        for(const row of grid) for (const col of grid) if(row.top===col.top){
          assert.ok(Math.abs(row.height-col.height)<=1 && Math.abs(row.width-col.width)<=1);
        }
        const tabs=await page.locator('.operations-tabs button').evaluateAll(nodes=>nodes.map(n=>n.getBoundingClientRect()));
        assert.ok(tabs.every(t=>Math.abs(t.height-tabs[0].height)<=1),'uneven tab heights');
        if(width>=360)assert.ok(tabs.at(-1).top < tabs[0].top+2*tabs[0].height,'at most two tab rows');
        await btn(page,'60분').click();
        await page.getByText('분별 요청과 오류 보기').click();
        assert.equal(await page.locator('.ops-table tbody tr').count(),60);
        if(width===390) {
          const old=reads;
          await Promise.all([
            page.waitForResponse(r=>r.url().endsWith('/api/operator/overview') && r.ok()),
            page.clock.fastForward(31000),
          ]);
          await page.locator('button[aria-label="요약 새로고침"]:enabled').waitFor();
          assert.ok(reads>old);
          assert.equal(await page.locator('.ops-table tbody tr:visible').count(),60);
          await btn(page,'30초 자동 갱신').click();
          await page.clock.fastForward(61000);
          await page.getByText(/집계 후 1분/).waitFor();
          fail=true;
          await btn(page,'요약 새로고침').click();
          await page.getByRole('alert').waitFor();
          assert.equal(await page.locator('.ops-bars').count(),0);
          fail=false;
          summary={...stats,traffic:{startedAt:ago(0),minutes:[]},unanswered:{count:0}};
          await btn(page,'요약 새로고침').click();
          await page.getByText(/완료된 API 요청이 없어요/).waitFor();
          await page.getByText('답변을 기다리는 문의가 없어요.').waitFor();
          summary=stats;
          await btn(page,'요약 새로고침').click();
        }
        await btn(page,'담당 팀 실패 보기').click();
        await btn(page,'실행 이력 열기').click();
        assert.equal(await page.getByLabel('작업 상태',{exact:true}).inputValue(),'FAILED');
        await btn(page,'실패 작업 재시도').waitFor();
        await btn(page,'실패 작업 재시도').click({trial:true});
        await check('run');
        await btn(page,'← 작업 목록').click();
      }
      await btn(page,'운영 문의함').click();
      await btn(page,'문의 열기').first().waitFor();
      await check('tickets');
      if(!before) {
        await btn(page,'문의 열기').first().click();
        await page.getByLabel('답변',{exact:true}).fill('팀 답변');
        await btn(page,'답변 저장').click({trial:true});
        await page.getByText(/문의 타임라인 ·/).click();
        await btn(page,'← 문의 목록').click();
        await page.getByLabel('접수 범위',{exact:true}).selectOption('GENERAL');
        await page.getByLabel('문의 유형',{exact:true}).selectOption('OTHER');
        await page.getByText(messages[1],{exact:true}).waitFor();
        assert.equal(await btn(page,'문의 열기').count(),1);
        await btn(page,'문의 열기').click();
        const reply=page.getByLabel('답변',{exact:true});
        await reply.fill('작성 중인 답변');
        if(width===390){
          incoming=true;
          await page.clock.fastForward(31000);
          await page.getByText(/새 문의가 도착했어요/).waitFor();
          await check('arrival');
          await btn(page,'알림 닫기').click();
        }
        assert.equal(await reply.inputValue(),'작성 중인 답변');
        await btn(page,'답변 저장').click({trial:true});
        await check('reply');
        await btn(page,'← 문의 목록').click();
        if(incoming){
          await page.getByText(arrival.title,{exact:true}).waitFor();
          assert.equal(await btn(page,'문의 열기').count(),2);
          await check('long-title');
        }
        await page.getByLabel('문의 상태',{exact:true}).selectOption('CLOSED');
        await page.getByText('조건에 맞는 문의가 없어요.').waitFor();
      }
      assert.deepEqual(errors,[]);
      console.log('PASS',width,before?'baseline':'summary, filters, automation, reply, empty, layout');
    } catch(e) {
      console.log('FAIL',width,errors,(await page.locator('body').innerText()).slice(0,320));
      throw e;
    } finally {await page.close();}
  }
} finally {await browser.close();}
