// node scripts/friend-tab-speed.mjs [frontend/dist] [--webkit] [--entry] [--hold] > result.json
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
const useEntry = process.argv.includes('--entry');
const holdMs = process.argv.includes('--hold') ? 80 : 0;
const browser = useWebKit ? await webkit.launch() : await chromium.launch({channel: 'chrome'});
const origin = 'http://localhost:43916';
const viewport = {width: 390, height: 844};
const teamDwellMs = 600;
const pairs = 3;
const entry = '/api/friends/entry';
const paths = ['/api/me', '/api/friends', entry];
// A single slow component still delays the whole response. For a common network
// delay, both old requests run in parallel and the new endpoint pays it once.
const scenarios = [
  {name: 'session-slow', meMs: 400, friendsMs: 0},
  {name: 'friends-slow', meMs: 0, friendsMs: 400},
  {name: 'both', meMs: 180, friendsMs: 180},
  {name: 'no-delay', meMs: 0, friendsMs: 0},
].map(s => ({...s, entryMs: useEntry ? Math.max(s.meMs, s.friendsMs) : null,
  condition: s.meMs === s.friendsMs ? 'common-delay' : 'single-slow-component'}));
const account = {id: 'user-a', displayName: '가을', today: '2026-12-24', timeZone: 'Asia/Seoul'};
const fixtures = {
  '/api/me': account,
  '/api/teams': {items: [{id: '124c2232-5509-494b-9209-37793a7131ba', name: '스터디', role: 'LEADER'}]},
  '/api/friends': {viewer: account.id, items: [
    {id: '8eb61f2f-b4bf-45cd-b9ea-056396cf96da', status: 'FRIEND', displayName: '겨울', note: null},
  ]},
  '/api/inbox/unread-count': {viewer: account.id, notices: 0, interactions: 0},
};
if (useEntry) fixtures[entry] = {account, ...fixtures['/api/friends']};
// Locator.click sends native mouse down and up, with delay between them. Keep
// the pointer type and target identical on both engines in the held-input run.
const activate = (link, delay = 0) => holdMs || useWebKit
  ? link.click({button: 'left', delay, modifiers: []}) : link.tap();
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
      let down, up, pointerType;
      link.addEventListener('pointerdown', event => {
        down = performance.now();
        pointerType = event.pointerType;
        window.friendInput = 'pressed';
      }, {capture:true, once:true});
      link.addEventListener('pointerup', () => { up = performance.now(); }, {capture:true, once:true});
      link.addEventListener('click', () => {
        const click = performance.now();
        window.friendInput = 'clicked';
        let shell, painted, enabled;
        const deadline = setTimeout(() => reject(Error('Friend row or management button unavailable')), 8000);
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
          const manage = row.closest('.friend-row')?.querySelector('.friend-manage:enabled');
          const box = manage?.getBoundingClientRect();
          const confirmed = manage && !manage.closest('[inert]') && box.width && box.height &&
            manage.contains(document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2));
          requestAnimationFrame(() => {
            if (painted == null) {
              painted = performance.now();
              enabled = !row.matches(':disabled') && !row.closest('[inert]');
            }
            if (!confirmed) { check(); return; }
            clearTimeout(deadline);
            resolve({click, down, up, pointerType, shell, painted, enabled, confirmedAt: performance.now()});
          });
        };
        requestAnimationFrame(check);
      }, {capture:true, once:true});
    });
  });
  await activate(nav, holdMs);
  const {click, down, up, pointerType, shell, painted, enabled, confirmedAt} = await page.evaluate(() => window.friendPaint);
  if (holdMs) assert.ok(pointerType === 'mouse' && up > down && click >= up, 'Missing held mouse input');
  // Do not stop counting when a locally available row wins the race with a fresh read.
  await sleep(100);
  await page.waitForFunction(() => window.friendReads.every(r => r.end != null), null, {timeout: 5000});
  const reads = await page.evaluate(() => {
    window.friendInput = undefined;
    return window.friendReads.splice(0);
  });
  return {
    pointerType, heldMs: up == null || down == null ? null : round(up - down),
    pointerToClickMs: down == null ? null : round(click - down),
    pointerToConfirmedMs: down == null ? null : round(confirmedAt - down),
    listLayoutMs: round(shell - click), confirmedMs: round(confirmedAt - click),
    clickToPaintMs: round(painted - click), pointerToPaintMs: down == null ? null : round(painted - down), enabled,
    requests: reads.map(({path,start,end,status,input}) => ({
      path, status, phase: input === 'clicked' ? 'afterClick' : 'beforeClick', duringPress: input === 'pressed',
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
      const delay = pathname === '/api/me' ? scenario.meMs : pathname === '/api/friends' ? scenario.friendsMs :
        pathname === entry ? scenario.entryMs : 0;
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
        const read = {path, start: performance.now(), input: window.friendInput};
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
    await activate(page.locator('.workspace-nav a[href="/teams"]'));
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
    medianHeldMs: median(samples.map(s => s.heldMs).filter(ms => ms != null)),
    medianPointerToClickMs: median(samples.map(s => s.pointerToClickMs).filter(ms => ms != null)),
    medianPointerToConfirmedMs: median(samples.map(s => s.pointerToConfirmedMs).filter(ms => ms != null)),
    medianListLayoutMs: median(samples.map(s => s.listLayoutMs)),
    confirmedMs: samples.map(s => s.confirmedMs),
    medianConfirmedMs: median(samples.map(s => s.confirmedMs)),
    clickToPaintMs: samples.map(s => s.clickToPaintMs),
    medianMs: median(samples.map(s => s.clickToPaintMs)),
    medianPointerMs: median(samples.map(s => s.pointerToPaintMs).filter(ms => ms != null)),
    enabledAtPaint: samples.filter(s => s.enabled).length,
    byPath: Object.fromEntries(paths.map(path => {
      const reads = requests.filter(r => r.path === path);
      const after = reads.filter(r => r.phase === 'afterClick');
      const pressed = reads.filter(r => r.duringPress);
      return [path, {beforeClick: reads.length - after.length, afterClick: after.length,
        duringPress: pressed.length, beforePress: reads.length - after.length - pressed.length,
        medianElapsedMs: median(reads.map(r => r.elapsedMs)),
        medianResponseFromClickMs: median([...pressed, ...after].map(r => r.responseMs))}];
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
    version: browser.version(), viewport, teamDwellMs, pairs, synthetic: true, entry: useEntry, holdMs,
    model: 'Common delay applies equally to each endpoint. Single-component scenarios hold entry for the slower delay. No server time savings assumed.',
    milestones: 'clickToPaintMs is the first visible name. confirmedMs requires its enabled management button to be hit-testable.',
    timing: 'Browser clock relative to click. beforeClick includes beforePress and duringPress. Response is fetch headers. Negative offsets precede click.',
    results,
  }, null, 2));
} finally {
  await browser.close();
}
