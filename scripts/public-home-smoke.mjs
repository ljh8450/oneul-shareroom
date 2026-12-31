// node scripts/public-home-smoke.mjs <playwright-core/index.mjs> [--webkit]
// The public marker is a display hint. Always require the normal session request.
import { strict as assert } from 'node:assert';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const safari = process.argv.includes('--webkit');
const browser = await (safari ? webkit.launch() : chromium.launch({ channel: 'chrome' }));
const site = 'https://public-home.invalid';
const dist = resolve('frontend/dist');
const html = readFileSync(resolve(dist, 'index.html'));
const oauth = '/oauth2/authorization/google';
try {
  for (const width of [390, 1366]) {
    for (const mode of ['guest', 'login', 'no-header', 'return', 'offline', 'account']) {
      const context = await browser.newContext({ viewport: { width, height: 844 }, serviceWorkers: 'block' });
      const session = Promise.withResolvers();
      const scripts = Promise.withResolvers();
      const opening = Promise.withResolvers();
      const errors = [];
      const nav = [];
      try {
        await context.addCookies([{ name: 'sr_analytics_v1', value: 'no', url: site }]);
        const page = await context.newPage();
        page.setDefaultTimeout(6000);
        page.on('pageerror', error => errors.push(error.message));
        page.on('console', message => {
          if (/hydrat|Minified React error/i.test(message.text())) errors.push(message.text());
        });
        if (mode === 'return') await page.addInitScript(() => sessionStorage.setItem('shareroom:login-attempt', '1'));
        await page.route('**/*', async route => {
          const { pathname, origin } = new URL(route.request().url());
          if (origin !== site || route.request().method() !== 'GET') return route.abort();
          if (pathname === '/') return route.fulfill({ contentType:'text/html; charset=utf-8', body:html,
            headers:mode === 'no-header' ? {} : { 'Server-Timing':'guest-home' } });
          if (pathname === '/api/me') {
            nav.push(pathname);
            opening.resolve();
            await session.promise;
            if (mode === 'offline') return route.abort();
            if (mode === 'account') return route.fulfill({ json: { id:'new-user', today:'2026-12-31', displayName:'새 계정', timeZone:'Asia/Seoul' } });
            return route.fulfill({ status:401, json:{code:'AUTH_REQUIRED'} });
          }
          if (pathname === oauth) {
            nav.push(pathname);
            return route.fulfill({ contentType:'text/html', body:'<p>OAuth</p>' });
          }
          if (/^\/assets\/[\w-]+\.js$/.test(pathname)) {
            await scripts.promise;
            return route.fulfill({ path:resolve(dist, pathname.slice(1)) });
          }
          return route.fulfill({status:404});
        });
        await page.goto(site, {waitUntil:'commit'});
        await opening.promise;
        await page.waitForFunction(() => document.readyState !== 'loading');
        const login = page.locator('.google-sign-in');
        const supports = await page.evaluate(() =>
          !!performance.getEntriesByType('navigation')[0].serverTiming?.some(m => m.name === 'guest-home'));
        const early = supports && mode !== 'return';
        if (!safari) assert.equal(supports, mode !== 'no-header');
        if (early) await login.waitFor();
        assert.equal(await login.isVisible(), early);
        if (mode === 'login' && early) {
          await login.click();
          await page.waitForURL(site + oauth);
          assert.equal(await page.evaluate(() => sessionStorage.getItem('shareroom:login-attempt')), '1');
          assert.deepEqual(nav, ['/api/me', oauth]);
        } else {
          if (early) await login.focus();
          session.resolve();
          if (mode === 'offline' || mode === 'account') {
            await login.waitFor({state:'hidden'});
            await page.locator('.start-view').waitFor();
          } else if (mode !== 'return') {
            await login.waitFor();
            const node = await login.elementHandle();
            await login.focus();
            scripts.resolve();
            await page.getByRole('button',{name:'분석 쿠키 설정'}).waitFor();
            assert(await node.evaluate(el => el.isConnected && document.activeElement === el));
            assert.equal(await login.getAttribute('href'), oauth);
            assert.equal(await page.locator('.session-panel .demo-entry').getAttribute('href'), '/demo-app.html');
          }
          assert.deepEqual(nav, ['/api/me']);
        }
        assert.deepEqual(errors, []);
        console.log('PASS',width, mode, early ? 'early' : 'guarded');
      } finally {
        await context.close();
        scripts.resolve();
        session.resolve();
      }
    }
  }
} finally {
  await browser.close();
}
