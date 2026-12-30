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
  const settings = page.locator('#analytics-settings');
  const choose = value => panel.locator('[value='+value+']').click();
  const events = () => page.evaluate(()=>window.dataLayer?.map(args=>Array.from(args)).filter(a=>a[0]==='event') ?? []);
  const discordLink = site+'/?utm_source=discord&utm_medium=social&utm_campaign=app_install';
  const appStart = page.locator('[data-start]');
  const checkSource = async source => assert.equal(await appStart.getAttribute('href'),
    'https://oneul-shareroom.onrender.com/?utm_source='+source);
  // Even a previous opt-in must not load a Google tag on an excluded visit.
  await page.goto(site+'/');
  for (const width of [1280,320]) {
    await page.setViewportSize({width,height:800});
    for (const path of ['/daily','/study','/']) {
      await page.goto(site+path);
      assert.equal(await page.getByText('서비스 이용 통계 안내').count(),0);
      assert.equal(await settings.locator('span').innerText(),'꺼짐');
      if (path === '/') {
        assert.ok(await panel.isHidden());
        await page.locator('.try-demo').click({trial:true});
        await settings.click();
      }
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      for (const button of await panel.getByRole('button').all()) {
        assert.ok((await button.boundingBox()).height>=44);
      }
      if (process.argv[3] && path==='/') await page.screenshot({path:resolve(process.argv[3],width+'.png')});
      await panel.getByRole('button',{name:'닫기'}).click();
      assert.deepEqual(await events(),[]);
      await page.locator('footer .privacy').click();
      await page.getByRole('heading',{name:'앱 방문과 가입 통계'}).waitFor();
      assert.equal(await panel.count(),0);
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      await page.getByText('← 오늘, 공유함 소개').click();
      await page.locator('.try-demo').waitFor();
      assert.ok(await panel.isHidden());
    }
  }
  assert.deepEqual(external,[]);
  await page.evaluate(()=>localStorage.setItem('guide-analytics-v1','yes'));
  for (const [path,referer] of [['/?utm_source=blackmango&utm_medium=referral&utm_campaign=open_beta',undefined],
    ['/?utm_source=discord&no_analytics=1','https://discord.com/'],
    ['/?utm_source=discord&utm_source=blackmango',undefined],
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
  await page.goto(discordLink);
  await settings.click();
  await choose('no');
  await checkSource('discord');
  assert.deepEqual(await events(),[]);
  assert.deepEqual(external,[]);
  for (const [referer,expected] of [
    ['https://discord.com/','discord'],['https://canary.discord.com/channels/private','discord'],
    ['https://discord.gg/private','discord'],['https://discordapp.com/','discord'],
    ['https://notdiscord.com/','other'],['https://discord.com.example.org/','other'],
    ['https://instagram.com/','social'],
  ]) {
    await page.goto(site+'/',{referer});
    await checkSource(expected);
  }
  await page.goto(site+'/?utm_source=google',{referer:'https://discord.com/'});
  await checkSource('google');
  assert.deepEqual(external,[]);
  await page.evaluate(()=>localStorage.removeItem('guide-analytics-v1'));
  await page.goto(site+'/?utm_source=chatgpt&secret=private#sensitive');
  await settings.click();
  await page.keyboard.press('Escape');
  assert.ok(await panel.isHidden());
  await settings.click();
  await choose('no');
  await page.reload();
  assert.deepEqual(external,[]);
  assert.ok(await panel.isHidden());
  await settings.click();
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
  assert.ok(await panel.isHidden());
  await settings.click();
  assert.equal(await panel.locator('[value=no]').innerText(),'허용 철회');
  await page.evaluate(()=>document.cookie='_ga=test; Path=/; Secure');
  await choose('no');
  assert.equal(await page.evaluate(()=>document.cookie.includes('_ga=')),false);
  assert.equal(await settings.locator('span').innerText(),'꺼짐');
  await page.goto(site+'/study');
  assert.equal(external.length,2);
  assert.deepEqual(await events(),[]);
  assert.ok(await panel.isHidden());
  await page.goto(discordLink+'&token=private#sensitive');
  await settings.click();
  await choose('yes');
  assert.equal(page.url(),site+'/?utm_source=discord');
  assert.equal((await events())[0][2].campaign_source,'discord');
  await page.reload();
  await checkSource('discord');
  await page.getByRole('link',{name:'하루 계획',exact:true}).click();
  await page.waitForLoadState('load');
  await checkSource('discord');
  await appStart.evaluate(el=>el.addEventListener('click',e=>e.preventDefault()));
  await appStart.click();
  const discordHits = await events();
  assert.deepEqual(discordHits.map(hit=>hit[1]),['page_view','planner_start']);
  for (const [, , details] of discordHits) {
    assert.equal(details.campaign_source,'discord');
    assert.equal(details.campaign_medium,'social');
    assert.equal(details.page_location,site+'/daily');
    assert.equal(details.page_referrer,'');
  }
  assert.doesNotMatch(JSON.stringify(discordHits),/private|sensitive|utm_/);
  const requestsBeforeGpc = external.length;
  await settings.click();
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  await page.addInitScript(()=>Object.defineProperty(navigator,'globalPrivacyControl',{value:true}));
  await page.reload();
  assert.ok(await panel.locator('[value=yes]').isDisabled());
  assert.equal(external.length,requestsBeforeGpc);
  console.log('PASS Discord attribution, opt-in, redaction, CTA, persistence, withdrawal, GPC, mobile');
} finally { await browser.close(); }
