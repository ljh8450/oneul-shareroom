// node scripts/guest-first-frame-smoke.mjs <playwright-core/index.mjs> <output> [static-root] [chrome|webkit]
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { extname, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const output = resolve(process.argv[3]);
const dist = resolve(process.argv[4] || 'frontend/dist');
const only = process.argv[5];
const documentHtml = readFileSync(resolve(dist, 'index.html'), 'utf8');
const loginPath = '/oauth2/authorization/google';
const attemptKey = 'shareroom:login-attempt';
const account = { id:'00000000-0000-4000-8000-000000000001', displayName:'프레임 검사', today:'2026-12-31', timeZone:'Asia/Seoul' };
const cases = [
  { name:'guest-401-first' },
  { name:'guest-bundle-first', bundleFirst:true },
  { name:'session-200-first', signedIn:true },
  { name:'session-bundle-first', signedIn:true, bundleFirst:true },
  { name:'partial-document', partial:true },
  { name:'no-marker', noMarker:true },
  { name:'different-marker', otherMarker:true },
  { name:'return-to-teams', storage:['shareroom:team-return','/teams'], skipEarlyRead:true },
  { name:'login-attempt', storage:[attemptKey,'1'] },
  // A previously signed-in browser confirms the 401 once before showing "expired".
  { name:'previous-session', storage:['shareroom:has-session','1'], expectedReads:2 },
  { name:'query', path:'/?source=qa' },
  { name:'fragment', path:'/#section', skipEarlyRead:true },
  { name:'native-login', activate:true },
];
const result = [];
const template = documentHtml.indexOf('<template id="guest-home">');
const cut = documentHtml.indexOf('class="session-note"', template);
const entry = documentHtml.match(/<script\b[^>]*\bsrc="(\/assets\/[^"]+\.js)"/)?.[1];
assert.ok(entry,'missing bundled application entry');
assert.ok(template > 0 && cut > template && cut < documentHtml.indexOf('</template>', template));
assert.ok(!only || ['chrome','webkit'].includes(only));
mkdirSync(output, { recursive:true });

function fixture(test) {
  const calls = [];
  // Each context gets a fresh loopback origin. Neither the module nor the response
  // can win the race by accident, even on a slow or busy development machine.
  const html = Promise.withResolvers(), session = Promise.withResolvers(), bundle = Promise.withResolvers();
  const server = createServer(async (req, res) => {
    const path = new URL(req.url, 'http://127.0.0.1').pathname;
    const json = (value, status=200) => res.writeHead(status, {
      'Content-Type':'application/json', 'Cache-Control':'no-store',
    }).end(JSON.stringify(value));
    if (req.method !== 'GET') return json({},405);
    if (path === '/') {
      res.writeHead(200, {
        'Content-Type':'text/html; charset=utf-8', 'Cache-Control':'no-store',
        ...(!test.noMarker && { 'Server-Timing': test.otherMarker ? 'not-guest-home' : 'guest-home' }),
      });
      if (test.partial) {
        res.write(documentHtml.slice(0, cut));
        await html.promise;
        return res.end(documentHtml.slice(cut));
      }
      return res.end(documentHtml);
    }
    if (path === '/api/me') {
      calls.push(req.headers['x-include-today'] || req.headers['x-include-teams'] || 'plain');
      await session.promise;
      return test.signedIn ? json(account) : json({ code:'AUTH_REQUIRED' },401);
    }
    if (path === '/api/today') return json({ date:account.today, timeZone:account.timeZone,
      tasks:[], events:[], meetings:[], unplannedTasks:[], progress:{ done:0,total:0 } });
    if (path === '/api/inbox/unread-count') return json({ viewer:account.id,notices:0,interactions:0 });
    if (path === '/api/study/me') return json({ date:account.today,now:'2026-12-31T03:00:00Z',session:null,
      goal:{ daily:60,version:1,minutes:{} },week:[0,0,0,0,0,0,0],taskSeconds:{},focusSeconds:0 });
    if (path.endsWith('/routine')) return json({ date:account.today,entries:[],templateId:null,templates:[] });
    if (path.endsWith('/candidates')) return json({ candidates:[],reflection:null });
    if (path.includes('/weeks/')) return json({ days:[] });
    if (path.startsWith('/api/ai/')) return json([]);
    if (path.startsWith('/api/')) return json({ items:[], viewer:account.id });
    if (/^\/(?:assets|icons)\/[\w.-]+$/.test(path)) {
      if (path === entry) await bundle.promise;
      const type = { '.js':'text/javascript','.css':'text/css','.svg':'image/svg+xml','.png':'image/png','.woff2':'font/woff2' };
      try {
        const bytes = readFileSync(resolve(dist, path.slice(1)));
        return res.writeHead(200, { 'Content-Type':type[extname(path)] || 'application/octet-stream' }).end(bytes);
      } catch { return json({},404); }
    }
    return json({},404);
  });
  return { server, calls, html, bundle, session };
}

// Register before the page's scripts. Parsing can span several frames. The
// first frame after interactive is the first one guaranteed a complete template.
function observe({ origin, storage }) {
  if (location.origin !== origin) return;
  if (storage) sessionStorage.setItem(...storage);
  const inspect = () => {
    const login = document.querySelector('#root .google-sign-in');
    const demo = document.querySelector('#root a.demo-entry');
    const rect = login?.getBoundingClientRect();
    const nav = performance.getEntriesByType('navigation')[0];
    return {
      marker:!!nav?.serverTiming?.some(metric => metric.name === 'guest-home'),
      supported:Array.isArray(nav?.serverTiming),
      state:document.readyState, at:performance.now(),
      login:login?.getAttribute('href') ?? null, demo:demo?.getAttribute('href') ?? null,
      opening:!!document.querySelector('#root .start-view'),
      visible:!!rect && rect.width > 0 && rect.height > 0 && rect.top < innerHeight && rect.bottom > 0 &&
        getComputedStyle(login).visibility === 'visible' && Number(getComputedStyle(login).opacity) > 0,
    };
  };
  document.addEventListener('readystatechange', () => {
    if (document.readyState === 'interactive') requestAnimationFrame(() => { window.firstGuestFrame = inspect(); });
  });
  window.readGuestFrame = inspect;
}

async function check(browser, engine, width, test) {
  const { server, calls, html, bundle, session } = fixture(test);
  server.listen(0, '127.0.0.1');
  await once(server,'listening');
  const origin = 'http://127.0.0.1:' + server.address().port;
  const context = await browser.newContext({ viewport:{ width,height:width < 640 ? 844 : 900 },
    isMobile:width < 640, hasTouch:width < 640, serviceWorkers:'block', locale:'ko-KR', timezoneId:'Asia/Seoul' });
  const row = { engine,width,scenario:test.name,calls,errors:[] };
  result.push(row);
  try {
    await context.addCookies([{ name:'sr_analytics_v1', value:'no', url:origin }]);
    await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
    await context.routeWebSocket('**/*', socket => socket.close());
    await context.addInitScript(observe, { origin,storage:test.storage });
    const page = await context.newPage();
    page.setDefaultTimeout(8500);
    page.on('pageerror', error => row.errors.push(error.message));
    const login = page.locator('#root .google-sign-in');
    const demo = page.locator('#root a.demo-entry');
    const hydrated = page.getByRole('button', { name:'분석 쿠키 설정' });
    const response = page.waitForResponse(res => res.url() === origin + '/api/me');
    response.catch(() => {});
    const frame = () => page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve(window.readGuestFrame())))));
    await page.goto(origin + (test.path || '/'), { waitUntil:'commit' });
    if (test.partial) {
      // Do not wait for a frame to finish the blocked HTTP response.
      await page.waitForFunction(() => document.getElementById('guest-home'), undefined, { polling: 20 });
      row.partial = await page.evaluate(() => window.readGuestFrame());
      assert.equal(row.partial.state,'loading');
      assert.equal(row.partial.login,null);
      assert.equal(row.partial.demo,'/demo.html');
      assert.ok(row.partial.opening);
      html.resolve();
    }
    await page.waitForFunction(() => window.firstGuestFrame);
    const initial = row.first = await page.evaluate(() => window.firstGuestFrame);
    const hinted = !test.noMarker && !test.otherMarker;
    if (engine === 'chromium' || initial.supported) assert.equal(initial.marker,hinted,'unexpected Server-Timing signal');
    const eligible = !test.storage && !test.path;
    const early = eligible && initial.marker;
    // The opening link gets the first paint. Guest links must follow without
    // waiting for either the held session response or the entry module.
    assert.equal(initial.login,null,'opening frame already replaced');
    assert.ok(initial.opening);
    assert.equal(initial.demo,'/demo.html');
    assert.equal(initial.visible,false);
    if (early) {
      await login.waitFor();
      row.preview = await frame();
      assert.equal(row.preview.login,loginPath);
      assert.equal(row.preview.visible,true);
      assert.equal(row.preview.demo,'/demo.html');
    }
    assert.equal(await page.locator('.team-site').count(),0);
    assert.equal(await demo.getAttribute('target'),'_blank');
    if (test.skipEarlyRead) assert.equal(calls.length,0);
    // A queued task must not bypass a negative guard.
    row.before = await frame();
    assert.equal(row.before.login,early ? loginPath : null);
    let anchor;
    async function focusLogin() {
      await login.click({ trial:true });
      await login.focus();
      anchor = await login.elementHandle();
      assert.equal(await login.getAttribute('href'),loginPath);
    }
    async function retained() {
      assert.ok(await anchor.evaluate(node => node.isConnected && document.activeElement === node &&
        document.querySelector('#root .google-sign-in') === node),'lost focused login anchor');
    }
    if (early) await focusLogin();
    if (test.activate && early) {
      // Test keyboard activation and the login-attempt record, never contact the OAuth provider.
      await login.evaluate(node => node.addEventListener('click',event => event.preventDefault(), { once:true }));
      await page.keyboard.press('Enter');
      assert.equal(await page.evaluate(key => sessionStorage.getItem(key),attemptKey),'1');
      row.activation = true;
    }
    const scriptFirst = test.bundleFirst || test.skipEarlyRead;
    if (scriptFirst) {
      bundle.resolve();
      await page.waitForLoadState('domcontentloaded');
      if (early) {
        await hydrated.waitFor();
        await retained();
      } else {
        assert.equal((await frame()).login,null);
      }
      if (test.name === 'return-to-teams') assert.equal(new URL(page.url()).pathname,'/teams');
    }
    session.resolve();
    assert.equal((await response).status(),test.signedIn ? 200 : 401);
    if (!scriptFirst) {
      if (test.signedIn) {
        await page.locator('#root .start-view').waitFor();
        assert.equal(await login.count(),0);
      } else if (eligible) {
        await login.waitFor();
        if (!anchor) await focusLogin();
        await retained();
      } else {
        assert.equal((await frame()).login,null,'guarded session rendered a guest preview');
      }
      bundle.resolve();
    }
    if (test.signedIn) {
      await page.locator('.team-account h2').filter({hasText:account.displayName}).waitFor();
      assert.equal(await login.count(),0);
      assert.equal(await demo.count(),0);
    } else {
      await hydrated.waitFor();
      await login.click({trial:true});
      assert.equal(await login.count(),1);
      assert.equal(await login.getAttribute('href'),loginPath);
      if (anchor) await retained();
      if (eligible) assert.equal(await demo.getAttribute('href'),'/demo-app.html');
    }
    row.final = await frame();
    if (anchor && !test.signedIn) await retained();
    assert.equal(calls.length,test.expectedReads ?? 1,'unexpected session request count');
    assert.deepEqual(row.errors,[]);
    row.pass = true;
    console.log('PASS',engine,width,test.name);
  } catch (error) {
    row.failure = String(error);
    throw error;
  } finally {
    html.resolve();
    session.resolve();
    bundle.resolve();
    await context.close();
    server.close();
    server.closeAllConnections();
    writeFileSync(resolve(output, 'guest-first-frame' + (only ? '-' + only : '') + '.json'), JSON.stringify(result,null,2));
  }
}

for (const engine of [chromium,webkit]) {
  if (only && only !== (engine === chromium ? 'chrome' : 'webkit')) continue;
  const browser = await engine.launch(engine === chromium ? { channel:'chrome' } : {});
  try {
    for (const width of [390,1366]) for (const test of cases) await check(browser,engine.name(),width,test);
  } finally {
    await browser.close();
  }
}
assert.equal(result.length, (only ? 2 : 4) * cases.length);
console.log('PASS first interactive frame, late account, late bundle and protected paths',result.length);
