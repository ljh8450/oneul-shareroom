// node scripts/friend-entry-smoke.mjs [frontend/dist] [--webkit] > result.json
// Intercept every request. Only synthetic accounts and in-memory mutations are used.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { resolve, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core');
const dist = resolve(process.argv.slice(2).find(arg => !arg.startsWith('--'))
  ?? fileURLToPath(new URL('../frontend/dist', import.meta.url)));
const html = await readFile(resolve(dist, 'index.html'), 'utf8');
const useWebKit = process.argv.includes('--webkit');
const browser = useWebKit ? await webkit.launch() : await chromium.launch({channel: 'chrome'});
const origin = 'https://qa.invalid';
const viewport = {width: 390, height: 844};
const me = '/api/me';
const list = '/api/friends';
const entry = list + '/entry';
const account = {id: 'user-a', displayName: '가을계정', today: '2026-12-24', timeZone: 'Asia/Seoul'};
const other = {...account, id: 'user-b', displayName: '여름계정'};
const friend = {id: '8eb61f2f-b4bf-45cd-b9ea-056396cf96da', status: 'FRIEND', displayName: '겨울친구', note: '비공개메모'};
const request = {id: '051af50c-9633-49a1-ba94-593b62cc67dc', status: 'RECEIVED', displayName: '받은요청', note: null};
const replacement = {id: '20d4fa50-0b95-4ee3-a91c-ddab23d92b01', status: 'FRIEND', displayName: '새로운친구', note: null};
const items = [friend, request];
const restricted = [friend.note, request.displayName];
const privateData = [friend.displayName, ...restricted];
const chat = list + '/' + friend.id + '/chat';
const cheer = list + '/' + friend.id + '/cheers';
const accept = list + '/' + request.id + '/accept';
const invitePreview = list + '/invitations/preview';
const token = 'synthetic-invitation-for-the-entry-test';
const results = [];

// Track hidden markup as well as data that flashes only between two assertions.
function installGuard(initial) {
  let fields = initial;
  let leaked = false;
  const inspect = records => {
    const matches = text => fields.some(field => text?.includes(field));
    leaked ||= matches(document.body?.innerHTML) || records.some(r => matches(r.oldValue) ||
      [...r.addedNodes].some(node => matches(node.outerHTML ?? node.textContent)));
  };
  const observer = new MutationObserver(inspect);
  observer.observe(document, {subtree: true, childList: true, attributeOldValue: true, characterDataOldValue: true});
  window.guard = next => {
    inspect(observer.takeRecords());
    const previous = leaked;
    fields = next;
    leaked = false;
    inspect([]);
    return previous;
  };
}

async function run(name, scenario, {direct = false, clock = false, writes = [], chats = 0} = {}) {
  const page = await browser.newPage({viewport, isMobile: true, hasTouch: true, serviceWorkers: 'block'});
  const state = {actor: account, items};
  const seen = [];
  const checks = [];
  const errors = [];
  const pending = new Map();
  const gates = new Map();
  const contact = page.locator('.friend-contact');
  const button = name => page.getByRole('button', {name, exact: true});
  const frames = () => page.evaluate(() => new Promise(resolve =>
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
  const watch = async (fields = []) => assert.equal(await page.evaluate(next => window.guard(next), fields),
    false, 'Unexpected private data in page markup');
  const nav = tab => {
    const link = page.locator('.workspace-nav a[href="/' + tab + '"]');
    return useWebKit ? link.click({modifiers: []}) : link.tap();
  };

  async function routeMock(route) {
    const req = route.request();
    const {origin: host, pathname: path} = new URL(req.url());
    if (host !== origin) return route.abort();
    if (!path.startsWith('/api/')) {
      const file = resolve(dist, /^\/(assets|icons)\//.test(path) ? path.slice(1) : 'index.html');
      assert.ok(file.startsWith(dist + sep));
      return route.fulfill({path: file});
    }
    const method = req.method();
    seen.push({method, path});
    if (method !== 'GET') {
      const headers = req.headers();
      if (method !== 'POST' || headers['x-csrf-token'] !== 'qa') errors.push('Unexpected write or CSRF token');
      if (path === cheer) {
        if (req.postDataJSON()?.phrase !== 'CONGRATS' || !headers['idempotency-key']) errors.push('Invalid cheer');
      } else if (path === accept) {
        state.items = [friend, {...request, status: 'FRIEND'}];
      } else if (path === invitePreview || path === list) {
        if (req.postDataJSON()?.token !== token) errors.push('Invalid invitation');
        if (path === invitePreview) return route.fulfill({json: {displayName: '초대친구', self: false}});
        state.items = [friend, {...request, status: 'SENT', displayName: '초대친구'}];
      } else errors.push('Unexpected write');
      return route.fulfill({status: 204});
    }
    const {actor, items} = state;
    const json = {
      [entry]: {account: actor, viewer: actor.id, items},
      [me]: actor,
      [list]: {viewer: actor.id, items},
      [chat]: {viewer: actor.id, items: [], nextCursor: null},
      '/api/teams': {items: [{id: '124c2232-5509-494b-9209-37793a7131ba', name: '스터디', role: 'LEADER'}]},
      '/api/inbox/unread-count': {viewer: actor.id, notices: 0, interactions: 0},
      '/api/notices': {items: [], nextCursor: null, unreadCount: 0},
      '/api/interactions': {viewer: actor.id, items: []},
      '/api/csrf': {headerName: 'X-CSRF-TOKEN', token: 'qa'},
    }[path];
    // Snapshot the response before waiting so late replies retain the original viewer.
    const reply = (path === entry && state.reply) || {status: json ? 200 : 404, json: json ?? {}};
    const gate = gates.get(path);
    if (gate) {
      gates.delete(path);
      pending.set(path, gate);
      await gate.promise;
      pending.delete(path);
    }
    return route.fulfill(reply);
  }

  function hold(path = entry) {
    const gate = Promise.withResolvers();
    gates.set(path, gate);
    return () => {
      assert.equal(pending.get(path), gate, 'Missing pending ' + path);
      gate.resolve();
    };
  }

  // Compare actual GETs since the previous checkpoint, including duplicate requests.
  let start = 0;
  async function check(label, expected, waiting = []) {
    await frames();
    const reads = seen.slice(start).filter(r => r.method === 'GET' && [entry, me, list].includes(r.path));
    const actual = reads.map(r => r.path).sort();
    const held = [...pending.keys()].sort();
    assert.deepEqual(actual, expected.toSorted(), label);
    assert.deepEqual(held, waiting.toSorted(), label + ' pending');
    checks.push({label, reads: actual, held});
    start = seen.length;
  }

  async function enter(path) {
    const waits = [...gates.keys()].map(p => page.waitForRequest(r => new URL(r.url()).pathname === p));
    await Promise.all([...waits, path ? page.goto(origin + path) : nav('friends')]);
  }

  // Stop before click. A response may already be ready, but the current team
  // and its session must stay intact until the user actually follows the link.
  const link = page.locator('.workspace-nav a[href="/friends"]');
  async function press({touch = false, delayed = false} = {}) {
    const release = delayed ? hold() : undefined;
    const box = await link.boundingBox();
    if (!touch) await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    const matches = r => new URL(r.url()).pathname === entry;
    await Promise.all([
      delayed ? page.waitForRequest(matches) : page.waitForResponse(matches),
      touch ? link.dispatchEvent('pointerdown', {pointerType: 'touch', pointerId: 7, isPrimary: true, button: 0})
        : page.mouse.down({button: 'left'}),
    ]);
    await check('pointerdown before click', [entry], delayed ? [entry] : []);
    assert.equal(new URL(page.url()).pathname, '/teams');
    assert.equal(await page.locator('.team-row').isVisible(), true);
    assert.equal(await contact.count(), 0);
    assert.equal(seen.some(r => r.method !== 'GET'), false);
    return release;
  }

  async function blocked(path) {
    const release = hold();
    await enter(path);
    await page.locator(path ? '.start-view, .session-loading, .friends-loading' : '.friends-loading').first().waitFor();
    await check('waiting for entry', [entry], [entry]);
    assert.equal(await page.locator('.friend-contact, .friend-requests, dialog.chat-dock, .friend-cheer-dialog').count(), 0);
    assert.equal(seen.some(r => r.method !== 'GET' || r.path.endsWith('/chat')), false);
    return release;
  }

  async function full() {
    await contact.filter({hasText: friend.note}).filter({hasText: friend.displayName}).waitFor();
    await page.locator('.friend-requests').filter({hasText: request.displayName}).waitFor();
    await page.locator('.friend-manage:enabled').waitFor();
  }

  async function fresh() {
    await contact.filter({hasText: replacement.displayName}).waitFor();
    assert.equal(await contact.count(), 1);
  }

  async function teams(waiting = []) {
    await nav('teams');
    await page.locator('.team-row').waitFor();
    await check('back to teams', [me], waiting);
  }

  try {
    page.setDefaultTimeout(7000);
    page.on('pageerror', error => errors.push(error.message));
    if (clock) await page.clock.install();
    await page.context().addCookies([{name: 'sr_analytics_v1', value: 'no', url: origin}]);
    await page.addInitScript(installGuard, privateData);
    await page.route('**/*', routeMock);
    if (!direct) {
      await page.goto(origin + '/teams');
      await page.locator('.team-row').waitFor();
      await check('initial teams', [me]);
    }
    await scenario({page, state, button, watch, check, hold, enter, blocked, full, fresh, teams, link, press, nav});
    await check('no extra reads', []);
    await watch();
    assert.deepEqual(seen.filter(r => r.method !== 'GET').map(r => r.path), writes);
    assert.deepEqual(seen.filter(r => r.path.endsWith('/chat')).map(r => r.path), Array(chats).fill(chat));
    assert.deepEqual(errors, []);
    results.push({name, passed: true, checks});
  } catch (error) {
    throw new Error(name + ' failed', {cause: error});
  } finally {
    for (const gate of pending.values()) gate.resolve();
    await page.close();
  }
}

try {
  for (const delayed of [false, true]) {
    await run(delayed ? 'reuse-pending-press' : 'reuse-ready-press', async ({page, press, check, watch, full}) => {
      const release = await press({delayed});
      if (!delayed) await watch();
      await page.mouse.up({button: 'left'});
      if (delayed) {
        await page.locator('.friends-loading').waitFor();
        await check('click joins pending entry', [], [entry]);
        await watch();
        release();
      }
      await full();
      await check('click consumes one entry', []);
    });
  }

  await run('ignore-modified-or-secondary-press', async ({link, check}) => {
    for (const input of [{isPrimary: false}, {button: 2}, {ctrlKey: true}, {shiftKey: true}]) {
      await link.dispatchEvent('pointerdown', {pointerType: 'mouse', isPrimary: true, button: 0, ...input});
    }
    await check('no intent to open this tab', []);
  });

  for (const interruption of ['pointercancel', 'released-outside', 'hidden', 'timeout', 'other-tab', 'account-change']) {
    await run('discard-press-' + interruption, async ({page, state, press, link, nav, check, fresh}) => {
      // Use synthetic touch events for interrupted gestures. A keyboard click
      // afterwards cannot replace a stale result with a second pointerdown.
      const switching = interruption === 'account-change';
      const release = await press({touch: interruption !== 'released-outside', delayed: switching});
      state.items = [replacement];
      if (interruption === 'released-outside') {
        await page.mouse.move(2, 2);
        await page.mouse.up();
      } else if (interruption === 'pointercancel') {
        await link.dispatchEvent('pointercancel', {pointerType: 'touch', pointerId: 7, isPrimary: true});
      } else if (interruption === 'hidden') {
        // Isolate the hidden event from the visible event's separate session check.
        await page.evaluate(() => {
          Object.defineProperty(document, 'hidden', {configurable: true, value: true});
          Object.defineProperty(document, 'visibilityState', {configurable: true, value: 'hidden'});
          document.dispatchEvent(new Event('visibilitychange'));
          delete document.hidden;
          delete document.visibilityState;
        });
      } else if (interruption === 'timeout') {
        await page.clock.fastForward(750);
      } else if (interruption === 'other-tab') {
        await nav('inbox');
        await page.locator('.inbox-panel').waitFor();
        await check('inbox navigation', [me]);
      } else {
        state.actor = other;
        await page.evaluate(() => window.dispatchEvent(new StorageEvent('storage',
          {key: 'shareroom:session-changed', newValue: 'changed'})));
        await page.locator('.team-account h2').filter({hasText: other.displayName}).waitFor({state: 'attached'});
        await page.locator('.team-row').waitFor();
        await check('new session before old reply', [me], [entry]);
        release();
      }
      await check('discarded without navigation to friends', []);
      assert.equal(await page.locator('.friend-contact, .friend-requests').count(), 0);
      await link.press('Enter');
      await fresh();
      await check('new entry after interruption', [entry]);
      if (switching) assert.match(await page.locator('.team-account h2').textContent(), new RegExp(other.displayName));
    }, {clock: interruption === 'timeout'});
  }

  await run('one-entry-then-parallel-preview', async ({page, watch, check, blocked, full, teams, hold, enter, button}) => {
    const release = await blocked();
    await watch();
    release();
    await full();
    await check('confirmed first list', []);
    await teams();
    await watch(privateData);
    const session = hold(me);
    const latest = hold(list);
    await enter();
    await page.locator('.friends-loading').waitFor();
    await check('repeat reads start together', [me, list], [me, list]);
    await watch(restricted);
    session();
    await page.locator('.friend-contact').filter({hasText: friend.displayName}).waitFor();
    assert.ok(await page.locator('.friend-manage').isDisabled());
    await page.locator('.friend-cheer').tap();
    await check('name only', [], [list]);
    assert.equal(await page.locator('.friend-cheer-dialog').count(), 0);
    await watch();
    latest();
    await page.locator('.friend-cheer-dialog').getByText(new RegExp(friend.note)).waitFor();
    await button('달성을 축하해요').tap();
    await button('응원 보내기').tap();
    await page.getByText(/님에게 응원을 보냈어요/).waitFor();
    await check('write rechecks account', [me]);
  }, {writes: [cheer]});

  await run('direct-empty-list-and-refresh', async ({page, state, watch, blocked, button, fresh, check}) => {
    state.items = [];
    const release = await blocked('/friends');
    release();
    await page.getByText(/친구 추가에서 링크나 QR/).waitFor();
    await check('empty is a valid result', []);
    state.items = [replacement];
    await button('새로고침').tap();
    await fresh();
    await check('manual reload', [list]);
    await watch();
  }, {direct: true});

  await run('direct-chat', async ({page, blocked, watch, check}) => {
    const release = await blocked('/friends#chat-' + friend.id);
    await watch();
    release();
    await page.getByRole('dialog', {name: '친구 채팅'}).waitFor();
    await page.locator('.chat-feed').getByText('첫 메시지를 남겨 보세요.').waitFor();
    await check('deep-linked chat', []);
  }, {direct: true, chats: 1});

  await run('direct-request-and-accept', async ({page, blocked, watch, full, button, check}) => {
    const release = await blocked('/friends#request-' + request.id);
    await watch();
    release();
    await full();
    await page.locator('.friend-requests [role=group]:focus').waitFor();
    await check('deep-linked request', []);
    await button('수락').tap();
    await page.locator('.friend-contact').filter({hasText: request.displayName}).waitFor();
    await check('accepted request updates list', [me, list]);
  }, {direct: true, writes: [accept]});

  await run('direct-invite', async ({page, blocked, watch, button, check}) => {
    const release = await blocked('/friends#invite=' + token);
    await watch();
    release();
    await page.locator('dialog.friend-add').getByText('초대친구').waitFor();
    assert.equal(new URL(page.url()).hash, '');
    await check('preview write verifies account', [me]);
    await button('요청 보내기').tap();
    await page.locator('.friend-requests').getByText('응답 대기 중').waitFor();
    await check('sent request updates list', [me, list]);
  }, {direct: true, writes: [invitePreview, list]});

  await run('account-switch-after-preview-expires', async ({page, state, enter, watch, full, teams, blocked, fresh, check}) => {
    await watch();
    await enter();
    await full();
    await check('original account', [entry]);
    await teams();
    await watch(privateData);
    await page.clock.fastForward(12_500);
    state.actor = other;
    state.items = [replacement];
    const release = await blocked();
    release();
    await fresh();
    assert.match(await page.locator('.team-account h2').textContent(), new RegExp(other.displayName));
    await check('new account with its own rows', []);
  }, {clock: true});

  await run('leave-while-pending', async ({state, blocked, teams, enter, fresh, check}) => {
    const late = await blocked();
    await teams([entry]);
    state.items = [replacement];
    await enter();
    await fresh();
    await check('second visit', [entry], [entry]);
    late();
    await check('late response ignored', []);
    await fresh();
  });

  for (const direct of [false, true]) {
    await run('legacy-404-' + (direct ? 'direct' : 'tab'), async ({state, blocked, watch, full, check}) => {
      state.reply = {status: 404, json: {code: 'NOT_FOUND'}};
      const release = await blocked(direct ? '/friends' : undefined);
      await watch();
      release();
      await full();
      await check('legacy fallback', [me, list]);
    }, {direct});

    await run(direct ? 'signed-out' : 'expired-rechecked', async ({page, state, enter, check}) => {
      state.reply = {status: 401, json: {code: 'AUTH_REQUIRED', items}};
      await enter(direct ? '/friends' : undefined);
      await page.locator('.google-sign-in').waitFor();
      if (!direct) await page.getByText(/로그인 시간이 만료됐어요/).waitFor();
      await check('sign-in required', direct ? [entry] : [entry, entry]);
    }, {direct});
  }

  for (const [label, reply] of Object.entries({
    'viewer-mismatch': {json: {account: other, viewer: account.id, items}},
    'invalid-account': {json: {account: {...other, timeZone: 'invalid'}, viewer: other.id, items}},
    'invalid-list': {json: {account: other, viewer: other.id, items: {items}}},
    'invalid-row': {json: {account: other, viewer: other.id, items: [friend, {...request, status: 'INVALID'}]}},
    'server-error': {status: 503, json: {code: 'SERVER_ERROR', items}},
  })) {
    await run(label + '-and-retry', async ({page, state, watch, enter, check, button, fresh}) => {
      await watch([...privateData, other.displayName]);
      state.reply = reply;
      await enter();
      await page.getByRole('heading', {name: '연결을 확인해 주세요'}).waitFor();
      await check('discard invalid response', [entry]);
      state.reply = undefined;
      state.items = [replacement];
      await button('다시 시도').tap();
      await fresh();
      await check('fresh retry', [entry]);
    });
  }

  console.log(JSON.stringify({
    bundle: html.match(/\/assets\/(index-[^"]+\.js)/)?.[1], engine: useWebKit ? 'webkit' : 'chrome',
    version: browser.version(), viewport, synthetic: true, results,
  }, null, 2));
} finally {
  await browser.close();
}
