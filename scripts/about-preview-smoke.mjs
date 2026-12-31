// node scripts/about-preview-smoke.mjs <playwright-core/index.mjs> <output> [frontend/dist] [--before] [--guide <public-site>]
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const output = resolve(process.argv[3]);
const dist = resolve(process.argv[4] ?? 'frontend/dist');
const before = process.argv.includes('--before');
const guide = process.argv.includes('--guide');
const dir = guide ? resolve(process.argv[process.argv.indexOf('--guide')+1]) : dist;
const origin = guide ? 'https://oneul-shareroom-guide.dev-miniberry.workers.dev' : 'https://qa.invalid';
const app = 'https://oneul-shareroom.onrender.com';
const path = guide ? '/' : '/about.html';
const file = guide ? 'index.html' : 'about.html';
const hash = async () => createHash('sha256').update(await readFile(resolve(dir,file))).digest('hex');
const initial = await hash();
// Playwright WebKit inserts this empty rule to synchronize animations before each capture.
const syncStyle = createHash('sha256').update('body {}').digest('base64');
const results = [];
await mkdir(output, { recursive: true });
for (const [engine,type] of Object.entries({ chrome: chromium, webkit })) {
  const browser = await type.launch(engine === 'chrome' ? { channel:'chrome', args:['--disable-background-networking'] } : {});
  try {
    for (const [width,height] of [[320,640],[390,844],[768,1024],[1366,900]]) {
      const page = await browser.newPage({ viewport:{width,height}, locale:'ko-KR', timezoneId:'Asia/Seoul',
        hasTouch:width < 1000, isMobile:width < 1000, serviceWorkers:'block' });
      page.setDefaultTimeout(8000);
      const name = engine + '-' + width;
      const errors = [];
      const metrics = { name, engine, version:browser.version(), width, height, errors, viewportWarnings:0 };
      results.push(metrics);
      const snap = (tag = '', fullPage = false) => page.screenshot({path:resolve(output,name+tag+'.png'),fullPage,caret:'initial'});
      page.on('pageerror', error => errors.push(error.message));
      page.on('console', message => {
        // WebKit ignores the Chromium keyboard-resize hint in the existing demo viewport.
        if (engine === 'webkit' && message.text() === 'Viewport argument key "interactive-widget" not recognized and ignored.')
          metrics.viewportWarnings++;
        else if (message.type() === 'error') errors.push(message.text());
      });
      await page.context().route('**/*', async route => {
        const request = route.request(), url = new URL(request.url());
        const demo = url.origin === (guide ? app : origin)
          && (url.pathname === '/demo.html' || url.pathname.startsWith('/assets/'));
        if ((!demo && url.origin !== origin) || request.method() !== 'GET' || url.pathname.startsWith('/api/')) {
          errors.push('Blocked ' + url.pathname);
          return route.abort();
        }
        let asset = url.pathname.slice(1) || 'index';
        if (guide && !asset.includes('.')) asset += '.html';
        const root = demo ? dist : dir;
        const target = resolve(root,asset);
        assert(target.startsWith(root+sep));
        // Only the self-contained demo embeds code. The public guide keeps its external-only policy.
        const doc = demo && asset === 'demo.html' ? await readFile(target, 'utf8') : '';
        const inline = tag => [...doc.matchAll(new RegExp('<'+tag+'[^>]*>([\\s\\S]*?)</'+tag+'>','g'))]
          .map(([,body]) => " 'sha256-"+createHash('sha256').update(body.replaceAll('\r\n','\n')).digest('base64')+"'").join('');
        await route.fulfill({path:target,headers:{
          'Content-Security-Policy':"default-src 'self'; script-src 'self'"+inline('script')+"; style-src 'self' 'sha256-"+syncStyle+"'"+inline('style')+"; img-src 'self' data:; connect-src 'none'; object-src 'none'",
        }});
      });
      try {
        await page.goto(origin + path);
        if (guide) {
          assert.ok(await page.locator('#analytics').isHidden());
          assert.equal(await page.locator('#analytics-settings span').innerText(),'꺼짐');
        }
        await page.evaluate(() => document.fonts.ready);
        assert.equal(await page.locator('[data-start]').getAttribute('href'),app+'/?utm_source=guide');
        for (const [label,target] of [['서비스 소개','about'],['하루 계획','daily'],['스터디','study'],['쿠키 및 개인정보 안내','cookies']]) {
          const link = page.getByRole('link',{name:label,exact:true});
          assert.equal(await link.getAttribute('href'),guide ? '/' + (target==='about'?'':target) : target + '.html');
        }
        metrics.first = await page.evaluate(() => {
          const bounds = selector => {
            const el = document.querySelector(selector);
            if (!el) return null;
            const { top,bottom } = el.getBoundingClientRect();
            return { top:Math.round(top), bottom:Math.round(bottom), visible:top>=0 && bottom<=innerHeight };
          };
          return { overflow:document.documentElement.scrollWidth-innerWidth, height:document.documentElement.scrollHeight,
            login:bounds('[data-start]'), demo:bounds('.try-demo'), firstTask:bounds('input[type=checkbox]') };
        });
        await snap();
        await snap('-full', true);
        assert.equal(metrics.first.overflow,0);
        if (!before) await exercise(page,metrics,snap);
        assert.deepEqual(errors,[]);
        metrics.pass = true;
        console.log('PASS',name,metrics.first.height,metrics.first.demo?.bottom,metrics.first.firstTask?.bottom);
      } catch (e) {
        metrics.pass = false;
        metrics.failure = e.message.slice(0,500);
        console.error('FAIL',name,metrics.failure);
        await snap('-failure').catch(()=>{});
      } finally {
        await page.close();
      }
    }
  } finally { await browser.close(); }
}
assert.equal(await hash(),initial);
const passed = results.filter(row=>row.pass).length;
await writeFile(resolve(output,'results.json'),JSON.stringify({hash:initial,guide,before,passed,total:results.length,results},null,2)+'\n');
assert.equal(passed,8);

async function exercise(page,metrics,snap) {
  assert(metrics.first.login.visible && metrics.first.demo.visible && metrics.first.firstTask.visible);
  assert(await page.evaluate(() => [...document.images].every(image => image.complete && image.naturalWidth > 0)));
  const tasks = page.locator('.tasks input');
  const count = page.locator('.landscape output b');
  assert.equal(await tasks.count(),3);
  assert.equal(await count.textContent(),'1');
  await tasks.first().focus();
  await page.keyboard.press('Space');
  assert.equal(await count.textContent(),'2');
  await page.locator('.tasks label').nth(1).click();
  assert.equal(await count.textContent(),'3');
  assert.equal(await page.locator('progress').getAttribute('value'),'3');
  await snap('-done');
  for (const label of await page.locator('.tasks label').all()) await label.click();
  assert.equal(await count.textContent(),'0');
  assert.equal(await page.locator('progress').getAttribute('value'),'0');
  assert.equal(await page.evaluate(() => sessionStorage.length),0);
  assert.equal(await page.locator('details').count(),before ? 4 : 5);
  for (const item of await page.locator('details').all()) {
    await item.locator('summary').click();
    assert(await item.locator('p').isVisible());
  }
  await page.getByText(/개인 메모는 내 기록으로 남아요/).waitFor();
  await page.getByText(/Google 계정으로 시작하고/).waitFor();
  assert(await page.evaluate(() => [...document.querySelectorAll('a,summary,.tasks label')]
    .filter(e=>e.getClientRects().length).every(e=>e.getBoundingClientRect().height>=44)));
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth-innerWidth),0);
  metrics.largeTextOverflow = await page.evaluate(() => {
    const sheet = document.styleSheets[0];
    const index = sheet.insertRule('html { font-size: 200% !important }');
    const extra = document.documentElement.scrollWidth - innerWidth;
    sheet.deleteRule(index);
    return extra;
  });
  assert.equal(metrics.largeTextOverflow,0,'large text overflow');
  metrics.routes = [];
  for (const [selector,fragment,label] of [['.try-demo','','오늘'],['.planner','#planner','일정'],['.team','#teams','팀'],['.friend','#friends','친구'],['.inbox','#inbox','알림함']]) {
    const link = page.locator(selector);
    const route = '/demo.html'+fragment;
    assert.equal(await link.getAttribute('href'),(guide?app:'')+route);
    await link.click();
    await page.waitForURL((guide?app:origin)+route);
    const active = page.locator('nav [aria-current=page]');
    await active.waitFor();
    assert((await active.innerText()).includes(label),'active '+label);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth-innerWidth),0);
    metrics.routes.push(route);
    await page.goBack();
    await page.locator('.try-demo').waitFor();
  }
  await page.goto(origin+path+'?no_analytics=1&utm_source=discord');
  assert.equal(new URL(await page.locator('[data-start]').getAttribute('href')).search,'?no_analytics=1');
  assert.equal(new URL(await page.locator('.inbox').evaluate(e=>e.href)).hash,'#inbox');
}
