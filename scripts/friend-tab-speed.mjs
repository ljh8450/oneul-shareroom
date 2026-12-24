// node scripts/friend-tab-speed.mjs [frontend/dist] [--webkit] > result.json
// Fresh profile per pair. Only synthetic accounts, contacts and responses are used.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { resolve, sep } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core');
const dist = resolve(process.argv.slice(2).find(arg => !arg.startsWith('--'))
  ?? fileURLToPath(new URL('../frontend/dist', import.meta.url)));
const html = await readFile(resolve(dist, 'index.html'), 'utf8');
const useWebKit = process.argv.includes('--webkit');
const browser = useWebKit ? await webkit.launch() : await chromium.launch({channel: 'chrome'});
const origin = 'http://localhost:43916';
const viewport = {width: 390, height: 844};
const teamDwellMs = 600;
const pairs = 3;
const paths = ['/api/me', '/api/friends'];
const scenarios = [
  {name: 'session-slow', meMs: 400, friendsMs: 0},
  {name: 'friends-slow', meMs: 0, friendsMs: 400},
  {name: 'both', meMs: 180, friendsMs: 180},
  {name: 'no-delay', meMs: 0, friendsMs: 0},
];
const account = {id: 'user-a', displayName: '가을', today: '2026-12-24', timeZone: 'Asia/Seoul'};
const fixtures = {
  '/api/me': account,
  '/api/teams': {items: [{id: '124c2232-5509-494b-9209-37793a7131ba', name: '스터디', role: 'LEADER'}]},
  '/api/friends': {viewer: account.id, items: [
    {id: '8eb61f2f-b4bf-45cd-b9ea-056396cf96da', status: 'FRIEND', displayName: '겨울', note: null},
  ]},
  '/api/inbox/unread-count': {viewer: account.id, notices: 0, interactions: 0},
};
const round = value => Math.round(value * 10) / 10;
const median = values => {
  const sorted = [...values].sort((a,b) => a-b);
  const mid = Math.floor(sorted.length / 2);
  return sorted.length ? round((sorted[mid] + sorted[sorted.length - 1 - mid]) / 2) : null;
};

async function measure(page) {
  await page.locator('.team-row').waitFor();
  // Permit intent-independent prefetch before the same, fixed tap in both builds.
  await sleep(teamDwellMs);
  const nav = page.locator('.workspace-nav a[href="/friends"]');
  await nav.evaluate(link => {
    window.friendPaint = new Promise((resolve, reject) => {
      let down;
      link.addEventListener('pointerdown', () => { down = performance.now(); }, {once:true});
      link.addEventListener('click', () => {
        const click = performance.now();
        let shell, painted, enabled;
        const deadline = setTimeout(() => reject(Error('Friend row was not displayed')), 8000);
        const check = () => {
          if (document.hidden) return reject(Error('Page went into the background'));
          if (shell == null && document.querySelector('.friend-list')?.getClientRects().length) {
            shell = performance.now();
          }
          const row = document.querySelector('.friend-contact');
          const rect = row?.getBoundingClientRect();
          if (location.pathname !== '/friends' || !row?.textContent.includes('겨울') ||
            !rect.width || !rect.height || rect.bottom <= 0 || rect.top >= innerHeight ||
            getComputedStyle(row).visibility !== 'visible') {
            requestAnimationFrame(check);
            return;
          }
          // Separate the first selectable name from the server-confirmed list.
          const confirmed = !!document.querySelector('.friend-manage:enabled');
          requestAnimationFrame(() => {
            if (painted == null) {
              painted = performance.now();
              enabled = !row.matches(':disabled') && !row.closest('[inert]');
            }
            if (!confirmed) { check(); return; }
            clearTimeout(deadline);
            resolve({click, down, shell, painted, enabled, confirmedAt: performance.now()});
          });
        };
        requestAnimationFrame(check);
      }, {capture:true, once:true});
    });
  });
  await nav.tap();
  const {click, down, shell, painted, enabled, confirmedAt} = await page.evaluate(() => window.friendPaint);
  // Do not stop counting when a locally available row wins the race with a fresh read.
  await sleep(100);
  await page.waitForFunction(() => window.friendReads.every(r => r.end != null), null, {timeout: 5000});
  const reads = await page.evaluate(() => window.friendReads.splice(0));
  return {
    listLayoutMs: round(shell - click), confirmedMs: round(confirmedAt - click),
    clickToPaintMs: round(painted - click), pointerToPaintMs: down == null ? null : round(painted - down), enabled,
    requests: reads.map(({path,start,end,status}) => ({
      path, status, phase: start < click ? 'beforeClick' : 'afterClick',
      startMs: round(start - click), responseMs: round(end - click), elapsedMs: round(end - start),
    })),
  };
}

async function sample(scenario) {
  const page = await browser.newPage({viewport, hasTouch: true, isMobile: true, serviceWorkers: 'block'});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(8000);
  try {
    await page.route('**/*', async route => {
      const {origin: host, pathname} = new URL(route.request().url());
      if (host !== origin) return route.abort();
      if (!pathname.startsWith('/api/')) {
        const file = resolve(dist, /^\/(assets|icons)\//.test(pathname) ? pathname.slice(1) : 'index.html');
        assert.ok(file.startsWith(dist + sep));
        return route.fulfill({path: file});
      }
      const delay = pathname === '/api/me' ? scenario.meMs : pathname === '/api/friends' ? scenario.friendsMs : 0;
      if (delay) await sleep(delay);
      const fixture = fixtures[pathname];
      return route.fulfill({status: fixture ? 200 : 404, json: fixture ?? {}});
    });
    // The app, taps and fetches use one browser clock. Preserve the original fetch promise.
    await page.addInitScript(watched => {
      const original = window.fetch.bind(window);
      window.friendReads = [];
      window.fetch = (...args) => {
        const path = new URL(args[0] instanceof Request ? args[0].url : args[0], location.href).pathname;
        if (!watched.includes(path)) return original(...args);
        const read = {path, start: performance.now()};
        window.friendReads.push(read);
        const response = original(...args);
        const finish = status => { read.status = status; read.end = performance.now(); };
        response.then(r => finish(r.status), error => finish(error.name));
        return response;
      };
    }, paths);
    await page.goto(origin + '/teams');
    await page.locator('.consent-close').click();
    const first = await measure(page);
    await page.locator('.workspace-nav a[href="/teams"]').tap();
    const repeat = await measure(page);
    assert.deepEqual(errors, []);
    return {first, repeat};
  } finally {
    await page.close();
  }
}

function summarize(samples) {
  const requests = samples.flatMap(s => s.requests);
  return {
    medianListLayoutMs: median(samples.map(s => s.listLayoutMs)),
    medianConfirmedMs: median(samples.map(s => s.confirmedMs)),
    clickToPaintMs: samples.map(s => s.clickToPaintMs),
    medianMs: median(samples.map(s => s.clickToPaintMs)),
    medianPointerMs: median(samples.map(s => s.pointerToPaintMs).filter(ms => ms != null)),
    enabledAtPaint: samples.filter(s => s.enabled).length,
    byPath: Object.fromEntries(paths.map(path => {
      const reads = requests.filter(r => r.path === path);
      const after = reads.filter(r => r.phase === 'afterClick');
      return [path, {beforeClick: reads.length - after.length, afterClick: after.length,
        medianElapsedMs: median(reads.map(r => r.elapsedMs)),
        medianResponseFromClickMs: median(after.map(r => r.responseMs))}];
    })),
  };
}

try {
  const results = [];
  for (const scenario of scenarios) {
    const samples = [];
    for (let i = 0; i < pairs; i++) samples.push(await sample(scenario));
    results.push({...scenario, first: summarize(samples.map(s => s.first)),
      repeat: summarize(samples.map(s => s.repeat)), samples});
  }
  console.log(JSON.stringify({
    bundle: html.match(/\/assets\/(index-[^"]+\.js)/)?.[1], engine: useWebKit ? 'webkit' : 'chrome',
    version: browser.version(), viewport, teamDwellMs, pairs, synthetic: true,
    timing: 'Browser clock relative to click. Before-click reads include the preceding team page and prefetch. Response is fetch headers.',
    results,
  }, null, 2));
} finally {
  await browser.close();
}
