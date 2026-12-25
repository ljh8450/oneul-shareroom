import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

// node scripts/next-meeting-smoke.mjs <playwright-core/index.mjs> <output-directory>
const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const dist = resolve('frontend/dist');
const browser = await chromium.launch({ channel: 'chrome', headless: true });
try {
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block' });
  await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
  page.setDefaultTimeout(5000);
  page.on('pageerror',e=>console.log('error',e.message));
  const teamId = '00000000-0000-4000-8000-000000000001';
  const id = '00000000-0000-4000-8000-000000000002';
  const nextId = '00000000-0000-4000-8000-000000000003';
  const team = '/teams/'+teamId, path = team+'/meetings/'+id, nextPath = team+'/meetings/'+nextId;
  let role = 'LEADER', failure = 0, writes = [], current, next;
  const detail = meeting => ({meeting, materials:[], preparations:[], reminderEnabled:false});
  const btn = name => page.getByRole('button',{name,exact:true});
  const preview = page.locator('#next-meeting-info');
  const link = page.getByRole('link',{name:'다음 회차 보기',exact:true});
  const snap = name => page.locator('.team-card').filter({hasText:'마무리 기록'}).first()
    .screenshot({path:resolve(process.argv[3],name+'.png')});
  await page.route('**/*',route=>{
    const url = new URL(route.request().url()), p = url.pathname;
    if (url.hostname !== 'qa.invalid') return route.abort();
    if (p.startsWith(team)) return route.fulfill({path:resolve(dist,'index.html')});
    if (/^\/assets\/[\w.-]+\.(js|css)$/.test(p)) return route.fulfill({path:resolve(dist,p.slice(1))});
    if (p === '/api'+path+'/finalize') {
      const body = route.request().postDataJSON();
      writes.push([route.request().headers()['idempotency-key'],body]);
      current = {...current, status:'COMPLETED', summary:body.summary, nextMeetingId:nextId, version:2};
      next = {...body.nextMeeting, id:nextId, teamId, version:1, previousMeetingId:id,
        status:body.nextMeeting.startsAt?'SCHEDULED':'UNSCHEDULED'};
      if (!next.startsAt && writes.length === 1) return route.abort();
      return route.fulfill({json:{meeting:current,nextMeeting:next}});
    }
    if (p === '/api'+nextPath && failure) return route.fulfill({status:failure,json:{}});
    const data = {
      '/api/csrf':{headerName:'X-CSRF-TOKEN',token:'qa'},
      '/api/me':{id:'qa',displayName:'테스트',timeZone:'Asia/Seoul',today:'2026-12-13'},
      ['/api'+team]:{team:{id:teamId,name:'독서팀',role},members:[]},
      ['/api'+path]:detail(current), ['/api'+nextPath]:detail(next),
    };
    if (p.endsWith('/shared-tasks') || p.endsWith('/materials')) return route.fulfill({json:{items:[]}});
    return route.fulfill({status:data[p]?200:404,json:data[p] ?? {}});
  });
  for (const scheduled of [true,false]) {
    writes = [];
    current = {id,teamId,title:'독서 회차',version:1,status:'SCHEDULED',startsAt:'2026-12-13T00:00:00Z'};
    await page.goto('https://qa.invalid'+path+'/finalize');
    await page.getByLabel('이번 회차 요약').fill('첫 장을 읽었습니다.');
    await btn('다음 회차').click();
    await page.getByLabel('다음 회차 제목').fill('두 번째 독서 모임');
    if (scheduled) {
      await btn('시각·링크').click();
      await page.locator('input[type=datetime-local]').first().fill('2026-12-15T00:15');
    }
    await btn('마무리 저장').click();
    if (!scheduled) {
      await btn('저장 결과 확인').click();
      await btn('내 저장 결과 다시 확인').click();
      await preview.waitFor();
      assert.ok(writes[0][0]);
      assert.deepEqual(writes[0],writes[1]);
    }
    await preview.waitFor().catch(async e=>{console.log(page.url(),writes.length,(await page.locator('body').innerText()).slice(0,450));throw e});
    assert.match(await preview.innerText(),scheduled?/12\. 15\..*12:15.*서울/:/일정 미정/);
    assert.equal(await link.getAttribute('href'),nextPath);
    await snap(scheduled?'scheduled':'unscheduled');
  }
  await link.click();
  await btn('일정 확정').waitFor();
  role = 'MEMBER';
  await page.reload();
  await page.getByRole('heading',{name:'두 번째 독서 모임'}).first().waitFor();
  assert.equal(await btn('일정 확정').count(),0);
  await page.goto('https://qa.invalid'+path);
  await preview.getByText('일정 미정').waitFor();
  next.status = 'CANCELED';
  await btn('회차 새로고침').click();
  await preview.getByText('취소').waitFor();
  assert.match(await preview.innerText(),/취소/);
  for (failure of [503,403]) {
    await page.reload();
    await btn('다음 회차 다시 확인').waitFor();
    assert.equal(await preview.count(),0);
    assert.equal(await link.count(),0);
    failure = 0;
    await btn('다음 회차 다시 확인').click();
    await preview.waitFor();
  }
  assert.equal(writes.length,2);
  console.log('PASS finalize, retry, Seoul date, roles, cancellation, access and recovery');
} finally { await browser.close(); }
