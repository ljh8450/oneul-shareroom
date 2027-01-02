// node scripts/secondary-entry-smoke.mjs /path/to/playwright-core/index.mjs [dist]
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const dist = resolve(process.argv[3] ?? 'frontend/dist');
const origin = 'https://qa.invalid';
const id = '00000000-0000-0000-0000-000000000001';
const account = { id, displayName: 'QA', today: '2027-01-01', timeZone: 'Asia/Seoul' };
const routes = [
  ['/', null, '.day-planner'],
  ['/support', 'SupportPage', '.team-page-heading'],
  ['/profile', 'ProfileSettings', '#profile-heading'],
  ['/notifications', 'NotificationSettings', '.notification-settings'],
];
for (const engine of [chromium, webkit]) {
  const browser = await engine.launch(engine === chromium ? { channel: 'chrome' } : {});
  try {
    for (const width of [390, 1366]) for (const [path, chunk, selector] of routes) {
      const page = await browser.newPage({ viewport: { width, height: 844 }, serviceWorkers: 'block' });
      page.setDefaultTimeout(7500);
      let fail = !!chunk;
      const errors = [], requests = [];
      page.on('pageerror', e => errors.push(e.message));
      await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
      await page.route('**/*', route => {
        const req = route.request(), url = new URL(req.url()), key = url.pathname;
        if (url.origin !== origin) return route.abort();
        if (req.isNavigationRequest()) return route.fulfill({ path: resolve(dist, 'index.html'), headers: { 'server-timing': 'app' } });
        if (/^\/(assets|icons)\/[\w.-]+$/.test(key)) {
          const name = key.match(/^\/assets\/(ProfileSettings|NotificationSettings|SupportPage)-[\w-]+\.js$/)?.[1];
          if (name) {
            requests.push(name);
            if (fail) return route.abort();
          }
          return route.fulfill({ path: resolve(dist, '.' + key) });
        }
        const data = {
          '/api/me': req.headers()['x-include-today'] === '1' ? { account, viewer: id,
            day: { date: account.today, timeZone: account.timeZone, tasks: [], unplannedTasks: [],
              meetings: [], events: [], progress: { total: 0, done: 0 } } } : account,
          '/api/teams': { items: [] },
          '/api/inbox/unread-count': { viewer: id, notices: 0, interactions: 0 },
        };
        return data[key] ? route.fulfill({ json: data[key] }) : route.fulfill({ status: 503, json: {} });
      });
      await page.goto(origin + path);
      if (chunk) {
        await page.locator('.screen-retry button').waitFor();
        // A failed warm-up can be retried once by the mounted screen.
        assert(requests.length >= 1 && requests.length <= 2);
        assert(requests.every(name => name === chunk));
        assert(await page.locator('.workspace-nav').first().isVisible());
        fail = false;
        requests.length = 0;
        await Promise.all([page.waitForNavigation(), page.locator('.screen-retry button').click()]);
      }
      await page.locator(selector).first().waitFor({ state: 'attached' });
      assert.deepEqual(requests, chunk ? [chunk] : []);
      assert.deepEqual(errors, []);
      console.log(engine.name(), width, chunk ?? 'today', 'ok');
      await page.close();
    }
  } finally { await browser.close(); }
}
