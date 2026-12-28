// Launched by OidcSessionIntegrationTest with the Vite build in Spring's static resources.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { appendFile } from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { flowing, instrument, stopped } from './meeting-media-browser-smoke.mjs';

const panel = page => page.getByRole('region', { name: '회차 통화', exact: true });
const button = (page, name) => panel(page).getByRole('button', { name, exact: true });
const click = (page, name) => button(page, name).click();
const elapsed = start => Math.ceil(performance.now() - start);
let step = 'setup';

async function exercise(browser, origin, oidc) {
  let pageErrors = 0;
  async function login(account) {
    const context = await browser.newContext({
      viewport: { width: 1440, height: 1000 }, locale: 'ko-KR', serviceWorkers: 'block'
    });
    context.setDefaultTimeout(20_000);
    context.on('page', page => page.on('pageerror', () => { pageErrors++; }));
    await context.addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
    await context.route(url => url.origin !== origin && url.origin !== oidc, route => route.abort());
    const page = await context.newPage();
    // Use this context's real cookie jar. HTTP redirects are not guaranteed to trigger
    // a second Playwright route. Select the synthetic account before following /authorize.
    const redirect = async (url, expected, pathname) => {
      const response = await context.request.get(url, { maxRedirects: 0 });
      assert.equal(response.status(), 302);
      const next = new URL(response.headers().location, url);
      assert.equal(next.origin, expected);
      assert.equal(next.pathname, pathname);
      return next;
    };
    const authorize = await redirect(origin + '/oauth2/authorization/google', oidc, '/authorize');
    assert.equal(authorize.searchParams.get('redirect_uri'), origin + '/login/oauth2/code/google');
    authorize.searchParams.set('fixture_account', account);
    const callback = await redirect(authorize.href, origin, '/login/oauth2/code/google');
    await redirect(callback.href, origin, '/');
    assert.equal((await context.request.get(origin + '/api/me', { maxRedirects: 0 })).status(), 200);
    return page;
  }

  async function read(page, path) {
    const result = await page.request.get(origin + path, { maxRedirects: 0 });
    assert.equal(result.status(), 200);
    return result.json();
  }
  async function write(page, path, method, data, expected, key) {
    const headers = { 'X-CSRF-TOKEN': (await read(page, '/api/csrf')).token };
    if (key) headers['Idempotency-Key'] = key;
    const response = await page.request.fetch(origin + path, { method, headers, data, maxRedirects: 0 });
    if (expected !== undefined) assert.equal(response.status(), expected);
    if (expected === 200 || expected === 201) return response.json();
    return response.status();
  }

  step = 'login';
  const owner = await login('repeat-a');
  const first = await login('repeat-b');
  const independent = await login('repeat-b');
  const outsider = await login('repeat-f');
  const second = await first.context().newPage();
  const who = async page => (await read(page, '/api/me')).id;
  const account = await who(first);
  assert.ok(account);
  assert.equal(await who(second), account);
  assert.equal(await who(independent), account);
  assert.notEqual(await who(outsider), account);

  step = 'team';
  const team = await write(owner, '/api/teams', 'POST', { name: '통화 복귀 시험' }, 201, randomUUID());
  const path = '/api/teams/' + team.id;
  async function invite() {
    const { inviteUrl } = await write(owner, path + '/invitations', 'POST', undefined, 201);
    const token = new URLSearchParams(new URL(inviteUrl).hash.slice(1)).get('token');
    await write(first, '/api/invitations/accept', 'POST', { token }, 200);
    const member = (await read(first, path)).members.find(m => m.role === 'MEMBER' && m.accountId === account);
    assert.ok(member?.membershipId);
    return member.membershipId;
  }
  const member = await invite();
  const { id } = await write(owner, path + '/meetings', 'POST',
    { title: '화면 공유 회수', startsAt: null, callUrl: null, preparations: [] }, 201);
  const room = path + '/meetings/' + id;
  const url = origin + room.slice(4) + '#live-stage';
  const media = room + '/media-session';
  const joinApi = (page, status = 200, key = randomUUID()) => write(page, media, 'POST', undefined, status, key);
  const sync = (page, peer, status = 200) => write(page, media + '/' + peer + '/sync', 'POST', undefined, status);
  const signal = (page, from, to, status) => write(page, media + '/' + from + '/signals/' + to, 'PUT',
    { type: from < to ? 'offer' : 'answer', sdp: 'synthetic description' }, status);
  const screen = (page, peer) => write(page, media + '/' + peer + '/sources/SCREEN', 'PUT', { enabled: true });
  const leave = (page, peer) => write(page, media + '/' + peer, 'DELETE', undefined, 204);
  const liveTracks = page => page.evaluate(() => window.testMedia.tracks.filter(t => t.readyState === 'live').length);
  async function watchCapture(page, count) {
    const live = await page.evaluate(() => {
      const media = window.testMedia;
      media.expected = media.tracks.filter(track => track.readyState === 'live');
      return media.expected.length;
    });
    assert.equal(live, count);
  }
  async function captureEnded(page) {
    await stopped(page);
    // Replacing the page would clear the instrumentation and make an empty every() pass.
    assert.ok(await page.evaluate(() => window.testMedia.expected?.length > 0 &&
      window.testMedia.expected.every(track => track.readyState === 'ended')));
  }

  step = 'sessions';
  await joinApi(outsider, 404);
  const key = randomUUID();
  const left = await joinApi(first, 200, key);
  const right = await joinApi(independent, 200, key);
  assert.deepEqual(left.ice.iceServers, []);
  assert.deepEqual(right.ice.iceServers, []);
  assert.notEqual(left.selfId, right.selfId);
  assert.equal(right.peers.length, 2);
  assert.equal((await joinApi(second, 200, key)).selfId, left.selfId);
  await sync(independent, left.selfId, 404);
  await leave(independent, left.selfId);
  assert.equal((await sync(first, left.selfId)).peers.length, 2);

  step = 'sharing';
  const results = await Promise.all([screen(first, left.selfId), screen(independent, right.selfId)]);
  assert.deepEqual([...results].sort(), [204, 409]);
  const winners = (await sync(first, left.selfId)).peers.filter(p => p.screen);
  assert.equal(winners.length, 1);
  assert.equal(winners[0].id, results[0] === 204 ? left.selfId : right.selfId);
  await signal(first, left.selfId, right.selfId, 204);
  assert.equal((await sync(independent, right.selfId)).signals.length, 1);
  const admitted = await joinApi(second);
  assert.notEqual(admitted.selfId, left.selfId);
  await signal(first, left.selfId, right.selfId, 404);
  await signal(independent, right.selfId, left.selfId, 404);
  assert.equal((await sync(independent, right.selfId)).signals.length, 0);
  await leave(independent, right.selfId);
  await leave(second, admitted.selfId);
  await independent.context().close();
  await outsider.context().close();

  async function join(page) {
    const [response] = await Promise.all([
      page.waitForResponse(r => r.url() === origin + media && r.request().method() === 'POST'),
      click(page, '통화 입장')
    ]);
    assert.equal(response.status(), 200);
    await button(page, '통화 나가기').waitFor();
    const state = await response.json();
    const self = state.peers.find(p => p.id === state.selfId);
    assert.ok(self && !self.microphone && !self.camera && !self.screen);
    assert.equal(await liveTracks(page), 0);
    return state;
  }
  async function enable(page, on, off) {
    await click(page, on);
    await button(page, off).waitFor();
  }
  async function alone(page) {
    await panel(page).getByText(/참가자 1명/).waitFor();
    await panel(page).locator('#meeting-shared-screen').waitFor({ state: 'detached' });
    await stopped(page);
  }

  await first.clock.install();
  for (const page of [first, second, owner]) {
    await instrument(page, origin);
    // A successful SPA document alone can hide a missing classpath bundle.
    // Check the browser's own responses without fetching assets a second time.
    const assets = new Map();
    const record = response => {
      const target = new URL(response.url());
      if (target.origin === origin && target.pathname.startsWith('/assets/')) {
        assets.set(response.url(), { status: response.status(), type: response.headers()['content-type'] ?? '' });
      }
    };
    page.on('response', record);
    step = 'document';
    const document = await page.goto(url, { waitUntil: 'domcontentloaded' });
    assert.equal(document.status(), 200);
    assert.equal(await page.locator('script[type="module"][src]').count(), 1);
    step = 'assets';
    const initial = await page.locator('script[type="module"][src],link[rel="stylesheet"][href]')
      .evaluateAll(nodes => nodes.map(node => node.src || node.href));
    for (const file of initial) {
      const response = assets.get(file);
      assert.equal(response?.status, 200);
      assert.match(response.type, file.endsWith('.css') ? /^text\/css/i : /javascript/i);
    }
    page.off('response', record);
    step = 'panel';
    await button(page, '통화 입장').waitFor();
  }
  step = 'sleep';
  const asleep = await join(first);
  await enable(first, '카메라 켜기', '카메라 끄기');
  await watchCapture(first, 1);
  await first.clock.pauseAt(new Date(await first.evaluate(() => Date.now() + 1000)));
  let renewals = 0;
  const count = req => { if (req.url().includes('/' + asleep.selfId + '/sync')) renewals++; };
  try {
    await delay(500);
    // LiveMeeting keeps an EventSource open. A fresh sync confirms the peer is still valid.
    await sync(second, asleep.selfId);
    first.on('request', count);
    await delay(21_000);
    assert.equal(renewals, 0);
    await sync(second, asleep.selfId, 404);
  } finally {
    first.off('request', count);
    await first.clock.resume();
  }
  await captureEnded(first);

  step = 'replace';
  const prior = await join(first);
  assert.notEqual(prior.selfId, asleep.selfId);
  await enable(first, '마이크 켜기', '마이크 끄기');
  await watchCapture(first, 1);
  const next = await join(second);
  const replacementStart = performance.now();
  await captureEnded(first);
  const replacementMs = elapsed(replacementStart);
  assert.notEqual(next.selfId, prior.selfId);
  assert.equal(next.peers.length, 1);
  const oldSync = await sync(first, prior.selfId, 404);
  const oldSignal = await signal(first, prior.selfId, next.selfId, 404);

  step = 'offline';
  await enable(second, '카메라 켜기', '카메라 끄기');
  await enable(second, '화면 공유 시작', '화면 공유 중지');
  await watchCapture(second, 2);
  const offlineStart = performance.now();
  await second.context().setOffline(true);
  await captureEnded(second);
  const offlineStopMs = elapsed(offlineStart);
  assert.equal(await second.evaluate(() => navigator.onLine), false);
  step = 'reconnect';
  await second.context().setOffline(false);
  await second.waitForFunction(() => navigator.onLine);
  const back = await join(second);
  assert.notEqual(back.selfId, next.selfId);
  assert.equal(back.peers.length, 1);
  await sync(second, next.selfId, 404);
  const observer = await join(owner);
  assert.equal(observer.peers.length, 2);
  assert.ok(observer.peers.every(p => !p.screen));

  step = 'media';
  await enable(second, '마이크 켜기', '마이크 끄기');
  await enable(second, '카메라 켜기', '카메라 끄기');
  await enable(second, '화면 공유 시작', '화면 공유 중지');
  await panel(owner).getByRole('link', { name: '공유 화면 보기' }).waitFor({ timeout: 32_000 });
  await Promise.all(['microphone', 'camera', 'screen'].map(source => flowing(owner, source)));
  await watchCapture(second, 3);
  assert.ok(await button(owner, '화면 공유 시작').isEnabled());

  step = 'revoke';
  const revokeStart = performance.now();
  await write(owner, path + '/members/' + member, 'DELETE', undefined, 204);
  const [revokeStopMs, observerRemovedMs] = await Promise.all([
    captureEnded(second).then(() => elapsed(revokeStart)),
    alone(owner).then(() => elapsed(revokeStart))
  ]);
  const revokedJoin = await joinApi(second, 404);
  const revokedSignal = await signal(second, back.selfId, observer.selfId, 404);
  await sync(second, back.selfId, 404);
  assert.equal((await sync(owner, observer.selfId)).peers.length, 1);

  step = 'reinvite';
  // The same membership row is reactivated with a new joined_at. Its old peer stays unusable.
  assert.equal(await invite(), member);
  await sync(second, back.selfId, 404);
  await signal(second, back.selfId, observer.selfId, 404);
  await second.goto(origin + '/teams');
  await second.goto(url);
  step = 'rejoin';
  const fresh = await join(second);
  assert.notEqual(fresh.selfId, back.selfId);
  assert.equal(fresh.peers.length, 2);
  assert.ok(fresh.peers.every(p => !p.screen));
  await leave(second, back.selfId);
  assert.equal((await sync(second, fresh.selfId)).peers.length, 2);

  step = 'handoff';
  await enable(owner, '화면 공유 시작', '화면 공유 중지');
  await flowing(second, 'screen');
  await enable(second, '화면 공유 시작', '화면 공유 중지');
  await flowing(owner, 'screen');
  assert.equal((await sync(second, fresh.selfId)).peers.filter(p => p.screen).length, 2);
  await click(owner, '화면 공유 중지');
  await panel(second).locator('#meeting-shared-screen').waitFor({ state: 'detached' });
  await flowing(owner, 'screen');
  await watchCapture(second, 1);
  step = 'leave';
  await click(second, '통화 나가기');
  await Promise.all([captureEnded(second), alone(owner)]);
  await sync(second, fresh.selfId, 404);

  step = 'finalize';
  const last = await join(second);
  assert.notEqual(last.selfId, fresh.selfId);
  await enable(second, '카메라 켜기', '카메라 끄기');
  await flowing(owner, 'camera');
  await watchCapture(second, 1);
  await write(owner, room + '/finalize', 'POST', { expectedVersion: 1, summary: '합성 시험 종료',
    nextMeeting: { title: '다음 회차', startsAt: null, callUrl: null, materialIds: [], preparations: [] }
  }, 201, randomUUID());
  await Promise.all([captureEnded(second), stopped(owner)]);
  await joinApi(owner, 404);
  await joinApi(second, 404);
  assert.equal(pageErrors, 0);
  return { tabs: 2, sessions: 2, screenWinners: winners.length, oldSync, oldSignal, offlineRejoined: true,
    revokedJoin, revokedSignal, newMembership: true, oldScreenReleased: true,
    replacementMs, offlineStopMs, revokeStopMs, observerRemovedMs };
}

async function main() {
  const env = process.env;
  const backend = new URL(env.SHAREROOM_BROWSER_BACKEND);
  const oidc = new URL(env.SHAREROOM_BROWSER_OIDC);
  assert.ok(backend.protocol === 'http:' && backend.hostname === 'localhost' && backend.port);
  assert.ok(oidc.protocol === 'http:' && oidc.hostname === '127.0.0.1' && oidc.port);
  assert.ok(!env.SHAREROOM_MEDIA_STUN_URLS && !env.SHAREROOM_MEDIA_TURN_URLS && !env.SHAREROOM_MEDIA_TURN_SECRET);
  assert.notEqual(env.SHAREROOM_MEDIA_RELAY_ONLY, 'true');
  const { chromium } = await import(env.SHAREROOM_PLAYWRIGHT_MODULE
    ? pathToFileURL(env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core');
  const browser = await chromium.launch({
    ...(env.SHAREROOM_CHROME_PATH ? { executablePath: env.SHAREROOM_CHROME_PATH } : { channel: 'chrome' }),
    args: ['--use-fake-device-for-media-stream', '--disable-background-networking']
  });
  try {
    const result = await exercise(browser, 'http://127.0.0.1:' + backend.port, oidc.origin);
    step = 'cleanup';
    return result;
  } finally {
    await browser.close();
  }
}

let line;
try {
  line = 'CALL_RECOVERY ' + JSON.stringify(await main());
} catch (error) {
  // Keep CI diagnostics independent of account names, requests, URLs, tokens and media.
  const lineNumber = /call-recovery-smoke\.mjs:(\d+):/.exec(error.stack ?? '')?.[1] ?? '0';
  const failure = error.name === 'TimeoutError' ? 'timeout' : error.code === 'ERR_ASSERTION' ? 'assertion' : 'other';
  console.log('CALL_DIAGNOSTIC ' + failure + ' line=' + lineNumber);
  line = 'CALL_FAILED ' + JSON.stringify({ step });
  process.exitCode = 1;
}
if (process.env.SHAREROOM_CALL_SUMMARY_FILE) {
  try {
    await appendFile(process.env.SHAREROOM_CALL_SUMMARY_FILE, line + '\n', { encoding: 'utf8', mode: 0o600 });
  } catch {
    line = 'CALL_FAILED ' + JSON.stringify({ step: 'cleanup' });
    process.exitCode = 1;
  }
}
console.log(line);
