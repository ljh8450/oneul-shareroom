import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const dist = resolve('frontend/dist');
const browser = await chromium.launch({ channel: 'chrome', headless: true });
try {
  for (const width of [390, 320, 768, 1366]) {
    const height = 844, count = 8;
    const page = await browser.newPage({ viewport: { width, height }, serviceWorkers: 'block' });
    await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
    page.setDefaultTimeout(3500);
    const date = '2026-12-13';
    const meetings = Array.from({length: count}, (_, i) => ({ id: 'm'+i, teamId: 't'+i, title: '주간 회의', startsAt: date+'T0'+i+':00:00Z' }));
    const tasks = Array.from({length: 4}, (_, i) => ({ id: 'p'+i, title: '개인 할 일 '+i, plannedDate: date, version: 1 }));
    let name = '테스트';
    await page.route('**/*', route => {
      const url = new URL(route.request().url()), path = url.pathname;
      if (url.hostname !== 'qa.invalid') return route.abort();
      if (path === '/today' || path === '/inbox') return route.fulfill({path: resolve(dist, 'index.html')});
      if (/^\/assets\/[\w.-]+\.(js|css)$/.test(path)) return route.fulfill({path: resolve(dist, path.slice(1))});
      const data = {
        '/api/me': {id: name, displayName: name, timeZone: 'Asia/Seoul', today: date},
        '/api/teams': {items: meetings.map(m => ({id: m.teamId, name: '팀'+m.id}))},
        '/api/notices': {items: [], unreadCount: 0, nextCursor: null},
        '/api/today': {date, meetings, tasks, events: [], unplannedTasks: [], progress: {total: 4, done: 0}},
      };
      return route.fulfill({status: data[path] ? 200 : 404, json: data[path] ?? {}});
    });
    for (const path of ['today', 'inbox']) {
      for (const [display, scale] of [['테스트',100], ['한글이름'.repeat(8),100], ['Account'.repeat(6),200], ['한글이름'.repeat(8),200]]) {
        name = display;
        await page.goto('https://qa.invalid/'+path);
        await page.locator(path === 'today' ? '.today-columns' : '#inbox-heading').waitFor();
        await page.addStyleTag({content:'html { font-size:'+scale+'% !important }'});
        const account = page.locator('.team-account');
        assert.equal(await account.locator('h2').innerText(), name+'님, 안녕하세요.');
        await account.getByRole('link').focus();
        await page.keyboard.press('Tab');
        assert.ok(await account.getByRole('button').evaluate(e => document.activeElement === e));
        await page.evaluate(() => scrollTo(0,0));
        const faults = await page.evaluate(() => {
          const nodes = [...document.querySelectorAll('.team-brand,.team-account h2,.team-account time,.team-account-actions > *, .workspace-nav a')];
          const rects = nodes.map(e => e.getBoundingClientRect());
          const bad = [];
          for (const [i,r] of rects.entries()) {
            if (r.left < 0 || r.right > innerWidth || nodes[i].scrollWidth > nodes[i].clientWidth+1 ||
              rects.slice(i+1).some(b => b.left < r.right && b.right > r.left && b.top < r.bottom && b.bottom > r.top)) bad.push(nodes[i].className || nodes[i].tagName);
          }
          if (document.documentElement.scrollWidth > innerWidth) {
            // SVG elements don't implement HTMLElement.innerText.
            const overflow = [...document.querySelectorAll('body *')]
              .map(e => ({ e, right: e.getBoundingClientRect().right }))
              .filter(item => item.right > innerWidth)
              .sort((a,b) => b.right - a.right)
              .slice(0,5);
            bad.push('overflow', ...overflow.map(({ e, right }) => ({
              element: e.localName, class: e.getAttribute('class'),
              label: (e.getAttribute('aria-label') || e.innerText || e.textContent || '').trim().slice(0,15),
              right: Math.ceil(right),
            })));
          }
          return bad;
        });
        if (faults.length) console.log({width, path, scale, faults});
        if (width === 390 && name === '테스트') {
          for (const el of await account.locator('h2,time').all()) {
            assert.ok(await el.evaluate(e => {const range = new Range(); range.selectNodeContents(e); return new Set([...range.getClientRects()].map(r => Math.round(r.top))).size === 1;}));
          }
          await page.screenshot({path:resolve(process.argv[3], path+'.png')});
        }
        if (faults.length) process.exitCode = 1;
      }
    }
    await page.close();
  }
} finally {
  await browser.close();
}
