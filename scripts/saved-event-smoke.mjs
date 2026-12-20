import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

// node scripts/team-context-smoke.mjs <playwright-core/index.mjs> <output-directory>
const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const dist = resolve('frontend/dist');
const browser = await chromium.launch({ channel: 'chrome', headless: true });
try {
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block' });
  await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
  page.setDefaultTimeout(5000);
  const date = '2026-12-13', tomorrow = '2026-12-14';
  const id = '00000000-0000-4000-8000-000000000011';
  const duplicate = {id:'00000000-0000-4000-8000-000000000022', title:'독서 약속', startsAt:'2026-12-13T15:00:00Z',version:1};
  const saved = {...duplicate,id, startsAt:'2026-12-13T15:01:00Z'};
  const writes = [];
  let removed = false, refreshFails = true;
  const btn = name => page.getByRole('button',{name,exact:true});
  const jump = btn('저장한 약속 보기');
  await page.route('**/*',route=>{
    const url = new URL(route.request().url()), p = url.pathname;
    if (url.hostname !== 'qa.invalid') return route.abort();
    if (p === '/today') return route.fulfill({path:resolve(dist,'index.html')});
    if (/^\/assets\/[\w.-]+\.(js|css)$/.test(p)) return route.fulfill({path:resolve(dist,p.slice(1))});
    if (p === '/api/planner/events') {
      writes.push(route.request().headers()['idempotency-key']);
      if (writes.length === 1) return route.abort();
      return route.fulfill({json:saved});
    }
    if (p === '/api/planner/events/'+id) {
      if (route.request().method()==='DELETE') { removed = true; return route.fulfill({status:204}); }
      if (route.request().method()==='PUT') return route.fulfill({status:409,json:{code:'VERSION_CONFLICT'}});
      return route.fulfill({json:{...saved,version:2}});
    }
    if (p === '/api/today' && writes.length > 1 && refreshFails) return route.fulfill({status:503,json:{}});
    const today = {date,meetings:[],tasks:[],unplannedTasks:[],events:[],progress:{total:0,done:0}};
    const data = {
      '/api/csrf':{headerName:'X-CSRF-TOKEN',token:'qa'},
      '/api/me':{id:'qa',displayName:'테스트',timeZone:'Asia/Seoul',today:date},
      '/api/today':today,
      ['/api/planner/days/'+tomorrow]:{...today,date:tomorrow,events:removed?[duplicate]:[duplicate,saved]},
    };
    return route.fulfill({status:data[p]?200:404,json:data[p] ?? {}});
  });
  await page.goto('https://qa.invalid/today');
  await btn('개인 약속 추가').click();
  await page.getByLabel('개인 약속 제목',{exact:true}).fill(saved.title);
  await page.locator('input[type=datetime-local]').first().fill('2026-12-14T00:01');
  await btn('저장').click();
  await page.locator('dialog [role=alert]').first().waitFor();
  assert.equal(await jump.count(),0);
  await btn('저장').click();
  await btn('오늘 다시 불러오기').waitFor();
  await jump.waitFor();
  refreshFails = false;
  assert.ok(writes[0] && writes[0] === writes[1]);
  assert.match(await page.locator('.team-message').filter({has:jump}).innerText(),/2026-12-14/);
  await page.screenshot({path:resolve(process.argv[3],'refresh-error.png')});
  await btn('오늘 다시 불러오기').click();
  await page.locator('.today-columns').waitFor();
  await page.screenshot({path:resolve(process.argv[3],'saved.png')});
  await jump.click();
  const buttons = page.locator('.planner-event-title');
  await buttons.nth(1).waitFor();
  assert.ok(await buttons.nth(1).evaluate(e=>e===document.activeElement));
  await page.screenshot({path:resolve(process.argv[3],'target.png')});
  await buttons.nth(1).click();
  await page.getByLabel('개인 약속 제목',{exact:true}).fill('충돌');
  await btn('저장').click();
  await page.locator('dialog [role=alert]').first().waitFor();
  assert.equal(await jump.count(),0);
  await page.keyboard.press('Escape');
  await page.goBack();
  await page.locator('time.today-date[datetime="2026-12-13"]').waitFor();
  removed = true;
  await page.goForward();
  await page.getByText(/이 날짜에 해당 약속이 없어요/).waitFor();
  assert.equal(await buttons.count(),1);
  assert.ok(!await buttons.first().evaluate(e=>e===document.activeElement));
  removed = false;
  await page.goBack();
  await page.locator('time.today-date[datetime="2026-12-13"]').waitFor();
  await page.route('**/api/today*', route => route.fulfill({json:{
    date,meetings:[],tasks:[],unplannedTasks:[],events:[{...saved,startsAt:'2026-12-13T14:00:00Z', endsAt:'2026-12-14T05:00:00Z'}],progress:{total:0,done:0}
  }}));
  await page.reload();
  await buttons.first().waitFor();
  await page.goForward();
  await buttons.nth(1).waitFor();
  assert.ok(await buttons.nth(1).evaluate(e=>e===document.activeElement));
  await btn('개인 약속 추가').click();
  await page.getByLabel('개인 약속 제목',{exact:true}).fill('같은 날');
  await page.locator('input[type=datetime-local]').first().fill('2026-12-14T00:01');
  await btn('저장').click();
  await page.locator('dialog.planner-editor').waitFor({state:'hidden'});
  await page.locator('.today-columns').waitFor();
  assert.equal(await jump.count(),0);
  await buttons.nth(1).click();
  await btn('삭제').click();
  await btn('삭제 확정').click();
  await page.getByText(/이 날짜에 해당 약속이 없어요/).waitFor();
  assert.equal(await jump.count(),0);
  console.log('PASS retry, Seoul midnight, duplicate names, conflict, history and deletion');
} finally { await browser.close(); }
