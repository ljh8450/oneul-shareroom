// node scripts/meeting-traffic-smoke.mjs [frontend/dist] [--previous] [--webkit]
// The HTTP fixture and EventSource are local browser doubles. Never contact a real room.
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core');
const previous = process.argv.includes('--previous');
const useWebKit = process.argv.includes('--webkit');
const dist = resolve(process.argv.slice(2).find(arg => !arg.startsWith('--')) ?? 'frontend/dist');
const browser = useWebKit ? await webkit.launch() : await chromium.launch({ channel: 'chrome' });
const origin = 'https://qa.invalid';
const me = '11111111-1111-4111-8111-111111111111', peer = '22222222-2222-4222-8222-222222222222';
const team = '/api/teams/' + me, room = team + '/meetings/' + peer;
const group = { id: me, name: '회의 시험', role: 'LEADER' };
const members = [me, peer].map((id, i) => ({ membershipId: id, accountId: id,
  displayName: i ? '민서' : '지우', role: i ? 'MEMBER' : 'LEADER' }));
const record = { id: peer, teamId: me, title: '회의', status: 'SCHEDULED', startsAt: '2026-12-25T10:00:00Z', version: 1 };
const data = {
  '/api/csrf': { token: 'local', headerName: 'X-CSRF-TOKEN' },
  '/api/me': { id: me, displayName: '지우', timeZone: 'Asia/Seoul', today: '2026-12-25' },
  '/api/inbox/unread-count': { viewer: me, notices: 0, interactions: 0 },
  '/api/teams': { items: [group] }, [team]: { team: group, members },
  [team + '/meetings']: { current: record, recent: [] }, [team + '/materials']: { items: [] },
  [room]: { meeting: record, materials: [], preparations: [], reminderEnabled: false },
  [room + '/stage']: { status: 'NOT_STARTED', slide: null }, [room + '/stage/decks']: { items: [], nextCursor: null },
  [room + '/followup-agenda']: { items: [] }, [room + '/shared-tasks']: { items: [] },
  [room + '/feedback']: { items: [], nextCursor: null }, [room + '/feedback-transfers']: { items: [], nextMeetingId: null },
  [room + '/chat/notice-source']: { message: null },
};
const related = ['/stage', '/stage/decks', '/followup-agenda', '/feedback', '/feedback-transfers'];
let head = 40, held, legacy = false, sessions = 0;
const reads = [], errors = [];
try {
  const tab = await browser.newPage({ serviceWorkers: 'block' });
  tab.setDefaultTimeout(7000);
  await tab.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
  await tab.addInitScript(() => {
    window.EventSource = class extends EventTarget {
      constructor() {
        super();
        window.fixture = this;
        queueMicrotask(() => {
          this.onopen?.();
          this.dispatchEvent(new Event('ready'));
        });
      }
      close() {}
    };
  });
  tab.on('pageerror', error => errors.push(error.message));
  await tab.route('**/*', async route => {
    const request = route.request(), url = new URL(request.url()), path = url.pathname;
    if (url.origin !== origin) return route.abort();
    if (request.isNavigationRequest()) return route.fulfill({ path: resolve(dist, 'index.html') });
    if (/^\/assets\/[\w.-]+\.(js|css)$/.test(path)) return route.fulfill({ path: resolve(dist, path.slice(1)) });
    if (path.startsWith('/api/interactions/read-chat/')) return route.fulfill({ status: 204 });
    if (path === '/api/me') sessions++;
    const endpoint = path.slice(room.length);
    if (path.startsWith(room) && (endpoint === '/chat' || related.includes(endpoint))) reads.push(endpoint + url.search);
    if (path === room + '/chat') {
      const before = Number(url.searchParams.get('cursor') ?? head + 1);
      const after = Number(url.searchParams.get('after') ?? 0);
      const items = [];
      for (let sequence = before - 1; sequence > after && items.length < 20; sequence--) {
        items.push({ id: 'message-' + sequence, sequence, body: '대화 ' + sequence,
          // Own messages keep read-receipt CSRF/session checks out of the reconnect assertion.
          authorMembershipId: me, createdAt: '2026-12-25T01:00:00Z' });
      }
      if (held) {
        held.started.resolve();
        await held.promise;
      }
      const last = items.at(-1)?.sequence;
      return route.fulfill({ json: { viewer: legacy ? undefined : me, items, nextCursor: last > after + 1 ? String(last) : null } });
    }
    return route.fulfill({ status: data[path] ? 200 : 404, json: data[path] ?? {} });
  });
  const event = (...kinds) => tab.evaluate(kinds => {
    for (const kind of kinds) window.fixture.dispatchEvent(new MessageEvent('change', { data: JSON.stringify({ kind }) }));
  }, kinds);
  const message = sequence => tab.getByText('대화 ' + sequence, { exact: true }).waitFor();
  await tab.goto(origin + room.slice('/api'.length) + '#meeting-chat');
  await tab.waitForLoadState('networkidle');
  await message(40);
  assert.deepEqual(errors, []);
  reads.length = 0;
  head++;
  await event(...Array(20).fill('CHAT'));
  await message(head);
  await tab.waitForTimeout(200);
  const opened = reads.splice(0).sort();
  assert.deepEqual(opened, previous ? ['/chat', ...related].sort() : ['/chat?after=40']);
  await tab.locator('.chat-feed button.chat-link').click();
  await message(2);
  if (!previous) {
    // A second event occurs after the server read first snapshotted the list.
    held = Promise.withResolvers();
    held.started = Promise.withResolvers();
    reads.length = 0;
    head++;
    await event('CHAT');
    const timeout = setTimeout(() => held.started.reject(new Error('Missing chat refresh')), 7000);
    try { await held.started.promise; } finally { clearTimeout(timeout); }
    head++;
    await event('CHAT');
    await tab.waitForTimeout(300);
    assert.deepEqual(reads, ['/chat?after=41']);
    held.resolve();
    held = undefined;
    await message(43);
    await message(42);
    await message(2);
    assert.deepEqual(reads, ['/chat?after=41', '/chat?after=42']);
    reads.length = 0;
    head += 23;
    await event('CHAT', 'STAGE');
    await message(head);
    await message(2);
    for (const path of related) assert.ok(reads.includes(path), 'mixed burst lost ' + path);
    assert.ok(reads.includes('/chat?cursor=47'), 'large burst missed the history boundary');
    assert.equal(await tab.locator('.chat-feed li:not(.chat-system)').count(), 65);
    const checked = sessions;
    legacy = true;
    head++;
    await event('CHAT');
    const retry = tab.locator('.chat-feed').getByRole('button', { name: '다시 불러오기' });
    await retry.waitFor();
    assert.equal(await tab.getByText('대화 67', { exact: true }).count(), 0);
    assert.equal(sessions, checked, 'legacy API must not start a session refresh loop');
    legacy = false;
    await retry.click();
    await message(head);
    await message(2);
  }
  await tab.getByRole('button', { name: '채팅 닫기' }).click();
  await tab.locator('.chat-feed').waitFor({ state: 'detached' });
  reads.length = 0;
  await event('CHAT');
  await tab.waitForTimeout(550);
  const closed = reads.splice(0).sort();
  assert.deepEqual(closed, previous ? related.sort() : []);
  assert.deepEqual(errors, []);
  console.log(JSON.stringify({ previous, engine: useWebKit ? 'webkit' : 'chrome', version: browser.version(), opened, closed }));
} finally {
  held?.resolve();
  await browser.close();
}
