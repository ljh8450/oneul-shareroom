// node scripts/guest-stream-smoke.mjs <playwright-core/index.mjs> <output> [static-root]
import { strict as assert } from 'node:assert';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
const dist = resolve(process.argv[4] || 'frontend/dist');
const html = readFileSync(resolve(dist, 'index.html'), 'utf8');
const oauth = '/oauth2/authorization/google';
const template = html.indexOf('<template id="guest-home">');
const cuts = [
  html.indexOf('<main', template),
  html.indexOf('</a>', html.indexOf(oauth, template)) + 4,
  html.indexOf('class="session-note"', template),
];
assert(template > 0 && cuts.every(n => n > template));
mkdirSync(out, { recursive: true });
let gate, cut, marker, calls;
const server = createServer(async (req, res) => {
  if (req.method !== 'GET') return res.writeHead(405).end();
  if (req.url === '/') {
    const context = gate;
    res.writeHead(200, { 'Content-Type':'text/html; charset=utf-8', 'Cache-Control':'no-store',
      ...marker && { 'Server-Timing':'guest-home' } });
    res.write(html.slice(0, cut));
    await context.promise;
    res.end(html.slice(cut));
  } else if (req.url === '/api/me') {
    calls++;
    res.writeHead(401, { 'Content-Type':'application/json' }).end('{"code":"AUTH_REQUIRED"}');
  } else if (/^\/assets\/[\w-]+\.js$/.test(req.url)) {
    res.writeHead(200, { 'Content-Type':'text/javascript' }).end(readFileSync(resolve(dist, req.url.slice(1))));
  } else res.writeHead(404).end();
});
server.listen(0, '127.0.0.1');
await once(server, 'listening');
const origin = 'http://127.0.0.1:' + server.address().port;
const checks = [];
try {
  for (const engine of [chromium, webkit]) {
    const browser = await engine.launch(engine === chromium ? { channel:'chrome' } : {});
    try {
      for (const width of [390, 1366]) for (marker of [false, true]) for (cut of cuts) {
        gate = Promise.withResolvers();
        calls = 0;
        const context = await browser.newContext({ viewport:{width,height:844}, serviceWorkers:'block', locale:'ko-KR' });
        const errors = [];
        try {
          await context.addCookies([{ name:'sr_analytics_v1',value:'no',url:origin }]);
          const page = await context.newPage();
          page.setDefaultTimeout(6000);
          page.on('pageerror', err => errors.push(err.message));
          await page.addInitScript(() => {
            const fetch = window.fetch;
            window.fetch = (...args) => {
              const response = fetch(...args);
              if (args[0] === '/api/me') response.then(() => { window.accountReceived = true; });
              return response;
            };
          });
          await page.goto(origin, {waitUntil:'commit'});
          // WebKit can suspend animation frames until this very response
          // completes. Never make completing the document depend on a paint.
          await page.waitForFunction(() => window.accountReceived && document.querySelector('#guest-home'),
            undefined, { polling: 20 });
          const opening = await page.evaluate(() => document.readyState === 'loading' &&
            !!document.querySelector('#root .start-view a[href="/demo.html"]') && !document.querySelector('.google-sign-in'));
          // Cross a task boundary after the 401 while the parser is still
          // blocked. The same usable link must survive the partial template.
          const partial = await page.evaluate(async () => {
            const link = document.querySelector('#root a.demo-entry');
            await new Promise(resolve => setTimeout(resolve, 0));
            return document.readyState === 'loading' && !!link?.isConnected &&
              link.getAttribute('href') === '/demo.html' && !document.querySelector('#root .google-sign-in');
          });
          gate.resolve();
          await page.getByRole('button', {name:'분석 쿠키 설정'}).waitFor();
          const login = page.locator('.google-sign-in');
          await login.click({trial:true});
          const href = await login.getAttribute('href');
          const complete = await page.evaluate(() => document.querySelectorAll('#root .google-sign-in').length === 1 &&
            !!document.querySelector('#root .session-note') && !document.querySelector('#root .start-view'));
          checks.push({engine:engine.name(), width, marker, cut, opening, partial, complete, calls, errors, href});
        } finally {
          gate.resolve();
          await context.close();
        }
      }
    } finally { await browser.close(); }
  }
} finally {
  gate?.resolve();
  server.close();
  writeFileSync(resolve(out, 'stream.json'), JSON.stringify(checks, null, 2));
}
const failed = checks.filter(row => !row.opening || !row.partial || !row.complete ||
  row.href !== oauth || row.calls !== 1 || row.errors.length);
console.log({checked:checks.length,failed:failed.length,example:failed[0]});
assert.equal(checks.length, 24);
assert.equal(failed.length, 0);
