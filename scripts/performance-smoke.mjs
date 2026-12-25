import { resolve } from 'node:path';
import { mkdir } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';

const { chromium } = await import(pathToFileURL(process.argv[2]));
const out = resolve(process.argv[3]);
await mkdir(out,{recursive:true});
const browser = await chromium.launch({channel:'chrome'});
try {
  for (const width of [360,1280,320]) {
    const page = await browser.newPage({viewport:{width,height:900},serviceWorkers:'block'});
    page.setDefaultTimeout(7000);
    await page.context().addCookies([{ name:'sr_analytics_v1',value:'no',url:'https://qa.invalid' }]);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    let master = true, fail = false, signedOut = false;
    const external = [];
    await page.route('**/*',route => {
      const url = new URL(route.request().url()), path = url.pathname;
      if (url.hostname !== 'qa.invalid') { external.push(url.hostname); return route.abort(); }
      const json = value => route.fulfill({json:value});
      if (path === '/api/me' && signedOut) return route.fulfill({status:401,json:{code:'AUTH_REQUIRED'}});
      if (path === '/api/me') return json({id:'qa', displayName:'운영 담당자', operator:true,master,
        timeZone:'Asia/Seoul',today:'2026-12-15'});
      if (path === '/api/operator/overview') return json({viewerId:'qa',asOf:'2026-12-15T06:01:00Z',traffic:{
          startedAt:'2026-12-15T06:00:00Z',minutes:[],lifetime:{at:'2026-12-01T00:00:00Z',requests:1250,totalMillis:5000,clientErrors:7,serverErrors:1}}});
      if (path === '/api/operator/performance') {
        if (fail) return route.fulfill({status:503,json:{code:'SERVER_ERROR'}});
        const days = Number(url.searchParams.get('days')) || 400;
        return json({viewerId:'qa',asOf:'2026-12-15T06:01:00Z',startedAt:'2025-11-11T09:01:00Z',
          dau:18,wau:53,mau:149,repeatWeekly:22,lastFailure:null,
          accountSignups:47,conversion:{startedAt:'2026-10-21T09:01:00Z',sessions:days===1?0:50,signups:days===1?0:12},
          retention:[{offsetDays:1,firstSignup:'2026-11-16',lastSignup:'2026-12-13',eligible:25,retained:7},
            {offsetDays:7,firstSignup:'2026-11-10',lastSignup:'2026-12-07',eligible:10,retained:0},
            {offsetDays:30,firstSignup:'2026-11-16',lastSignup:'2026-11-14',eligible:0,retained:0}],
          channelStartedAt:'2026-10-21T09:01:00Z',
          acquisitions:['NAVER','GOOGLE','CHATGPT','DISCORD','SOCIAL'].map((channel,i)=>({channel,
            visitors:days===1?0:32-i*3,sessions:days===1?0:[20,16,6,5,3][i],signups:days===1?0:[5,4,1,2,0][i],
            retention:[1,7,30].map((offsetDays,n)=>({offsetDays,firstSignup:'2026-10-21',
              lastSignup:i===2?'2026-10-20':'2026-11-14',eligible:i===2?0:10,retained:i===1?0:5-n}))})),
          days:Array.from({length:days},(_,i)=>({date:new Date(Date.UTC(2026,11,16-days+i)).toISOString().slice(0,10),
            active:i===days-1?18:12+i%5*4, entries:42})),
          sources:[{channel:'GOOGLE',entries:22*days},{channel:'NAVER',entries:6*days},{channel:'CHATGPT',entries:5*days},
            {channel:'DISCORD',entries:5*days},{channel:'SOCIAL',entries:4*days}]});
      }
      if (path.startsWith('/api/')) return json({items:[]});
      return route.fulfill({path:resolve('frontend/dist',path==='/'||path==='/operations'?'index.html':path.slice(1))});
    });
    const button = name => page.getByRole('button',{name,exact:true});
    const check = async key => {
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),key+' overflow '+width);
      await page.screenshot({path:resolve(out,key+'-'+width+'.png'),fullPage:true});
    };
    await page.goto('https://qa.invalid/operations');
    await button('전체 기간').click();
    await page.getByText('1,250건').waitFor();
    await check('traffic-all');
    await button('서비스 성과').click();
    await page.getByText('유입 경로 · 앱 진입 294회').waitFor();
    assert.equal(await page.locator('.perf-funnel strong').innerText(),'24.0%');
    assert.deepEqual(await page.locator('.perf-retention strong').allTextContents(),['28.0%','0.0%','관찰 중']);
    assert.equal(await page.getByText('검은망고').count(),0);
    const naver = page.getByRole('row').filter({hasText:'네이버'});
    assert.deepEqual(await naver.locator('td').allTextContents(),
      ['32명','20회','5명','25.0%','50.0%5 / 10명','40.0%4 / 10명','30.0%3 / 10명']);
    const discord = page.getByRole('row').filter({hasText:'디스코드'});
    assert.deepEqual((await discord.locator('td').allTextContents()).slice(0,4),['23명','5회','2명','40.0%']);
    assert.equal(await page.getByRole('row').filter({hasText:'소셜 미디어'}).locator('td').first().textContent(),'20명');
    assert.equal(await page.getByRole('progressbar',{name:'디스코드'}).getAttribute('value'),'35');
    await page.getByText('경로별 리텐션 계산 기준').click();
    await page.getByText('D30 · 2026-10-21 ~ 2026-11-14 가입자').waitFor();
    await page.getByText('경로별 리텐션 계산 기준').click();
    await check('performance');
    await page.locator('.perf-acquisition').screenshot({path:resolve(out,'channels-'+width+'.png')});
    await button('전체 기간').click();
    await page.getByText(/서비스 시작부터 전체 가입 기록/).waitFor();
    assert.equal(await discord.locator('[data-title="방문자(30일)"]').textContent(),'23명');
    await check('lifetime');
    const bars = page.locator('.perf-bars > div');
    await page.getByText(/월별 하루 최대치/).waitFor();
    assert.equal(await bars.count(),14);
    assert.ok(await bars.first().evaluate(el => el.getBoundingClientRect().width >= 1),'visible chart bars');
    await page.getByText('날짜별 수치 보기').click();
    assert.equal(await page.locator('.perf-grid tbody tr').count(),400);
    assert.equal(await page.locator('.perf-grid tbody tr').first().locator('td').first().textContent(),'2026-12-15');
    assert.match(await page.locator('.perf-grid tbody tr').last().locator('td').first().textContent(),/^2025-/);
    await page.getByText('날짜별 수치 보기').click();
    await button('오늘').click();
    await page.getByText('비로그인 진입 0회 → 신규 가입 0명').waitFor();
    assert.equal(await discord.locator('[data-title="방문자"]').textContent(),'0명');
    assert.equal(await page.locator('.perf-funnel strong').innerText(),'—');
    assert.equal(await naver.locator('td').nth(3).innerText().then(t=>t.endsWith('—')),true);
    await button('30일').click();
    await page.getByText('유입 경로 · 앱 진입 1,260회').waitFor();
    assert.equal(await page.getByRole('progressbar',{name:'디스코드'}).getAttribute('value'),'150');
    await page.getByText('날짜별 수치 보기').click();
    assert.equal(await page.locator('.performance details tbody tr').count(),30);
    fail = true;
    await button('새로고침').click();
    await page.locator('.performance [role=alert]').waitFor();
    assert.equal(await page.locator('.perf-cards').count(),0);
    fail = false;
    await button('새로고침').click();
    await page.locator('.perf-cards').waitFor();
    master = false;
    await page.reload();
    await button('운영 요약').waitFor();
    assert.equal(await button('서비스 성과').count(),0);
    await page.goto('https://qa.invalid/about.html',{referer:'https://chatgpt.com/c/private'});
    await check('guide');
    await page.getByRole('link',{name:'하루 계획',exact:true}).click();
    await page.waitForLoadState('load');
    assert.equal(await page.locator('[data-start]').getAttribute('href'),'https://oneul-shareroom.onrender.com/?utm_source=chatgpt');
    // First-time, signed-out visitors only start a visit on the consented reload.
    signedOut = true;
    await page.context().clearCookies();
    await page.goto('https://qa.invalid/about.html?utm_source=discord&utm_medium=social&utm_campaign=app_install');
    const start = new URL(await page.locator('[data-start]').getAttribute('href'));
    assert.equal(start.search,'?utm_source=discord');
    const landing = 'https://qa.invalid/' + start.search;
    await page.goto(landing);
    await page.getByRole('heading',{name:'로그인',exact:true,includeHidden:true}).waitFor({state:'attached'});
    const reload = page.waitForRequest(r=>r.isNavigationRequest() && r.url()===landing);
    await button('허용').click();
    assert.match((await (await reload).allHeaders()).cookie ?? '',/sr_analytics_v1=yes/);
    await page.getByRole('link',{name:'Google로 로그인'}).waitFor();
    assert.deepEqual(errors,[]);
    assert.ok(!external.some(h=>h.includes('mangomarket')||h.includes('blackmango')));
    console.log(width,'passed');
    await page.close();
  }
} finally { await browser.close(); }
