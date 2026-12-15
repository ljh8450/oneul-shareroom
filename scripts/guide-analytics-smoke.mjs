import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';
const { chromium } = await import(pathToFileURL(process.argv[2]));
const browser = await chromium.launch({channel:'chrome'});
const site = 'https://oneul-shareroom-guide.dev-miniberry.workers.dev';
try {
  const page = await browser.newPage({viewport:{width:320,height:730}});
  page.setDefaultTimeout(5000);
  const external = [];
  await page.route('**/*',route => {
    const url = new URL(route.request().url());
    if (url.origin !== site) {
      external.push(url.href);
      return route.fulfill({contentType:'text/javascript',body:'/* intercepted */'});
    }
    let file = url.pathname.slice(1) || 'index';
    if (!file.includes('.')) file += '.html';
    return route.fulfill({path:resolve('public-site',file)});
  });
  const panel = page.locator('#analytics');
  const choose = value => panel.locator('[value='+value+']').click();
  const events = () => page.evaluate(()=>window.dataLayer?.map(args=>Array.from(args)).filter(a=>a[0]==='event') ?? []);
  // Even a previous opt-in must not load a Google tag on an excluded visit.
  await page.goto(site+'/');
  await page.evaluate(()=>localStorage.setItem('guide-analytics-v1','yes'));
  for (const [path,referer] of [['/?utm_source=blackmango&utm_medium=referral&utm_campaign=open_beta',undefined],
    ['/?utm_source=google','https://www.mangomarket.ai.kr/service/fixture'],
    ['/','https://mangomarket.ai.kr/service/fixture']]) {
    await page.goto(site+path,{referer});
    assert.equal(await panel.isHidden(),true);
    assert.deepEqual(await events(),[]);
    await page.reload();
    await page.getByRole('link',{name:'하루 계획',exact:true}).click();
    await page.waitForLoadState('load');
    assert.equal(await page.locator('[data-start]').getAttribute('href'),'https://oneul-shareroom.onrender.com/?no_analytics=1');
    assert.deepEqual(external,[]);
  }
  await page.evaluate(()=>localStorage.removeItem('guide-analytics-v1'));
  await page.goto(site+'/?utm_source=chatgpt&secret=private#sensitive');
  await choose('no');
  await page.reload();
  assert.deepEqual(external,[]);
  await panel.locator('summary').click();
  await choose('yes');
  await page.waitForFunction(()=>window.dataLayer?.length);
  await page.locator('[data-start]').evaluate(el=>el.addEventListener('click',e=>e.preventDefault()));
  await page.locator('[data-start]').click();
  const hits = await events();
  assert.deepEqual(hits.map(hit=>hit[1]),['page_view','planner_start']);
  assert.equal(hits[0][2].campaign_source,'chatgpt');
  assert.doesNotMatch(JSON.stringify(hits),/private|sensitive/);
  assert.deepEqual(external,['https://www.googletagmanager.com/gtag/js?id=G-M207PYS2GS']);
  await page.goto(site+'/daily');
  assert.equal((await events()).length,1);
  await panel.locator('summary').click();
  await choose('no');
  await page.goto(site+'/study');
  assert.equal(external.length,2);
  assert.deepEqual(await events(),[]);
  await panel.locator('summary').click();
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  await page.addInitScript(()=>Object.defineProperty(navigator,'globalPrivacyControl',{value:true}));
  await page.reload();
  assert.ok(await panel.locator('[value=yes]').isDisabled());
  assert.equal(external.length,2);
  console.log('PASS opt-in, redaction, CTA, persistence, withdrawal, GPC, mobile');
} finally { await browser.close(); }
