import assert from 'node:assert/strict';
import { mkdir, readFile } from 'node:fs/promises';
import { createServer, request as proxyRequest } from 'node:http';
import { extname, resolve, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const { chromium } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core');
const backend = new URL(process.env.SHAREROOM_BROWSER_BACKEND);
assert.equal(backend.origin.startsWith('http://localhost:'), true);
const oidc = new URL(process.env.SHAREROOM_BROWSER_OIDC);
assert.equal(oidc.hostname, '127.0.0.1');

const deviceSmoke = process.env.SHAREROOM_DEVICE_SMOKE === '1';
const clockSmoke = process.env.SHAREROOM_CLOCK_SMOKE === '1';
const reentrySmoke = process.env.SHAREROOM_REENTRY_SMOKE === '1';
const dist = (deviceSmoke || clockSmoke) && process.env.SHAREROOM_DEVICE_DIST ? resolve(process.env.SHAREROOM_DEVICE_DIST)
  : fileURLToPath(new URL('../frontend/dist', import.meta.url));
const output = resolve(process.env.SHAREROOM_BROWSER_OUTPUT ?? 'build/team-browser');
const contentTypes = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png',
  '.webmanifest': 'application/manifest+json', '.svg': 'image/svg+xml',
};
const createKeys = [];
const teamCreateStatuses = [];
const nextAccount = new WeakMap();
const invitePosts = [];

function relay(request, response) {
  const create = request.url === '/api/teams' && request.method === 'POST';
  if (create) createKeys.push(request.headers['idempotency-key']);
  const firstCreate = create && createKeys.length === 1;
  const target = proxyRequest(new URL(request.url, backend), {
    method: request.method,
    headers: request.headers,
  }, upstream => {
    if (create) teamCreateStatuses.push(upstream.statusCode);
    if (request.url === '/api/invitations/accept' && request.method === 'POST') invitePosts.push(upstream.statusCode);
    if (firstCreate && !deviceSmoke && !clockSmoke && !reentrySmoke && process.env.SHAREROOM_COLLAB_SMOKE !== '1' && process.env.SHAREROOM_CHAT_REGRESSION !== '1'
        && process.env.SHAREROOM_OPERATIONS_SMOKE !== '1') {
      upstream.resume().once('end', () => {
        response.writeHead(502, { 'Content-Type': 'application/json' });
        response.end('{"code":"SERVER_ERROR"}');
      });
      return;
    }
    // WebKit skips Playwright routes on redirects. Select the mock account before following one.
    const account = request.headers['x-test-mobile-account'];
    if (request.url === '/oauth2/authorization/google' && upstream.statusCode === 302
      && (account === 'a' || account === 'b')) {
      const url = new URL(upstream.headers.location);
      if (url.origin === oidc.origin && url.pathname === '/authorize') {
        url.searchParams.set('fixture_account', account);
        upstream.headers.location = url.href;
      }
    }
    response.writeHead(upstream.statusCode, upstream.headers);
    upstream.pipe(response);
  });
  target.on('error', () => {
    response.statusCode = 502;
    response.end();
  });
  response.on('close', () => target.destroy());
  request.pipe(target);
}

const server = createServer(async (request, response) => {
  const { pathname } = new URL(request.url, 'http://localhost');
  if (pathname.startsWith('/api/') || pathname.startsWith('/oauth2/') || pathname.startsWith('/login/oauth2/')) {
    return relay(request, response);
  }
  const path = resolve(dist, pathname === '/' || pathname === '/teams' || pathname === '/today' || pathname === '/invite'
    || pathname === '/notifications' || pathname === '/inbox' || pathname === '/support' || pathname === '/operations'
    || pathname === '/profile' || pathname === '/friends' || pathname.startsWith('/personal-reminders/')
    || pathname.startsWith('/teams/')
    ? 'index.html' : '.' + pathname);
  try {
    if (!path.startsWith(dist + sep)) throw new Error('Invalid path.');
    const content = await readFile(path);
    response.writeHead(200, { 'Content-Type': contentTypes[extname(path)] ?? 'application/octet-stream' });
    response.end(content);
  } catch {
    response.statusCode = 404;
    response.end();
  }
});

await mkdir(output, { recursive: true });
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
const address = 'http://127.0.0.1:' + server.address().port;
const mediaSmoke = process.env.SHAREROOM_MEDIA_SMOKE === '1';
const browser = await chromium.launch({
  ...(process.env.SHAREROOM_CHROME_PATH ? { executablePath: process.env.SHAREROOM_CHROME_PATH } : { channel: 'chrome' }),
  args: (deviceSmoke || mediaSmoke || process.env.SHAREROOM_AI_BROWSER_SMOKE==='1') ? ['--use-fake-device-for-media-stream'] : [],
});
const errors = [];
const unexpectedTabs = [];
const externalPopups = new WeakSet();

async function page(viewport) {
  const context = await browser.newContext({ viewport });
  await context.addCookies([{ name: 'sr_analytics_v1', value: 'no', url: address }]);
  const tab = await context.newPage();
  if (clockSmoke) await context.route('**/*', route =>
    [address, oidc.origin].includes(new URL(route.request().url()).origin) ? route.continue() : route.abort());
  tab.setDefaultTimeout(12_000);
  tab.on('pageerror', error => errors.push(error.message));
  tab.context().on('page', () => {
    if (!externalPopups.delete(tab.context())) unexpectedTabs.push(`${viewport.width}×${viewport.height}`);
  });
  await tab.route(url => url.origin === oidc.origin && url.pathname === '/authorize', async route => {
    const url = new URL(route.request().url());
    assert.equal(url.searchParams.get('prompt'), 'select_account');
    assert.equal(new URL(url.searchParams.get('redirect_uri')).origin, address);
    url.searchParams.set('fixture_account', nextAccount.get(tab));
    await route.continue({ url: url.href });
  });
  return tab;
}

async function openLink(tab, link) {
  const url = new URL(link);
  assert.equal(url.pathname, '/invite');
  assert.equal(url.search, '');
  await tab.goto(address + url.pathname + url.hash);
  await tab.waitForURL(value => value.pathname === '/invite' && !value.hash);
  assert.equal(new URL(tab.url()).hash, '');
}

function signIn(tab, account) {
  nextAccount.set(tab, account);
  return tab.getByRole('link', { name: 'Google로 로그인' }).click();
}

function heading(tab, title) {
  return tab.getByRole('heading', { name: title, exact: true });
}

async function expire(kind, id) {
  const url = new URL('/browser-fixture/expire', oidc);
  url.search = new URLSearchParams({ kind, id }).toString();
  assert.equal((await fetch(url, { method: 'POST' })).status, 200);
}

try {
  if (clockSmoke) {
    const { exerciseClocks } = await import('./reliability/clocks.mjs');
    await exerciseClocks({ page, signIn, address, oidc });
    assert.deepEqual(errors, []);
  } else if (reentrySmoke) {
    const { exerciseAttachmentRecovery } = await import('./attachment-recovery-smoke.mjs');
    await exerciseAttachmentRecovery({ page, signIn, address, output });
    assert.deepEqual(errors, []);
  } else if (deviceSmoke) {
    const { exerciseDevices } = await import('./devices-browser-smoke.mjs');
    await exerciseDevices({ page, signIn, address, oidc, expire });
    assert.deepEqual(errors, []);
  } else if (process.env.SHAREROOM_OPERATIONS_SMOKE === '1') {
    const { exerciseSupport } = await import('./support-browser-smoke.mjs');
    await exerciseSupport({ page, signIn, address, oidc, output });
    assert.deepEqual(errors, []);
  } else if (process.env.SHAREROOM_CHAT_REGRESSION === '1') {
    // Exercise individual dependencies of the call chat without the full team lifecycle.
    const fixture = { page, signIn, address, output };
    assert.ok(mediaSmoke || process.env.SHAREROOM_LIVE_MEETING_SMOKE === '1' || process.env.SHAREROOM_NOTICE_BROWSER_SMOKE === '1');
    if (mediaSmoke) await (await import('./meeting-media-browser-smoke.mjs')).exerciseMeetingMedia(fixture);
    if (process.env.SHAREROOM_LIVE_MEETING_SMOKE === '1')
      await (await import('./live-meeting-browser-smoke.mjs')).exerciseLiveMeeting(fixture);
    if (process.env.SHAREROOM_NOTICE_BROWSER_SMOKE === '1')
      await (await import('./notice-browser-smoke.mjs')).exerciseNotices(fixture);
    assert.deepEqual(errors, []);
  } else if (process.env.SHAREROOM_COLLAB_SMOKE === '1') {
    const { exerciseCollaboration } = await import('./collaboration-browser-smoke.mjs');
    await exerciseCollaboration({ page, signIn, address, output });
    assert.deepEqual(errors, []);
  } else {
  if (process.env.SHAREROOM_RESTART_SMOKE === '1') {
    const { exerciseRestart } = await import('./restart-browser-smoke.mjs');
    await exerciseRestart({ chromium, address, oidc, output });
  }
  const leader = await page({ width: 1440, height: 900 });
  await leader.addInitScript(() => {
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: () => Promise.reject(new Error('Denied for this test.')) },
    });
  });
  await leader.goto(address + '/teams');
  await signIn(leader, 'a');
  await heading(leader, '내 팀').waitFor();
  await leader.getByText(/아직 참여 중인 팀이 없어요/).waitFor();
  await leader.getByRole('button', { name: '팀 만들기' }).click();
  const name = leader.getByRole('textbox', { name: '팀 이름' });
  assert.equal(await name.evaluate(input => input === document.activeElement), true);
  await leader.getByRole('button', { name: '팀 생성', exact: true }).click();
  await leader.getByText(/팀 이름을 1자 이상/).waitFor();
  await name.fill('데이터베이스 스터디');
  await leader.screenshot({ path: resolve(output, '01-team-create.png') });
  await leader.getByRole('button', { name: '팀 생성', exact: true }).click();
  await leader.getByRole('alert').filter({ hasText: '연결을 확인하고' }).waitFor();
  assert.equal(await name.inputValue(), '데이터베이스 스터디');
  await leader.getByRole('button', { name: '팀 생성', exact: true }).click();
  await heading(leader, '데이터베이스 스터디').waitFor();
  assert.deepEqual(teamCreateStatuses, [201, 200]);
  assert.equal(createKeys[0] === createKeys[1] && Boolean(createKeys[0]), true);
  const team = leader.url();
  const workspaceDocument = await leader.evaluate(() => performance.timeOrigin);
  const releaseAccount = Promise.withResolvers();
  await leader.route('**/api/me', async route => {
    await releaseAccount.promise;
    await route.continue();
  }, { times: 1 });
  try {
    await leader.getByRole('link', { name: '‹ 내 팀' }).click();
    await leader.getByRole('status').filter({ hasText: '화면을 준비하고 있어요.' }).waitFor();
    assert.equal(await leader.getByRole('region', { name: '계정과 로그인' }).count(), 0);
    assert.equal(await leader.getByRole('navigation', { name: '주요 탐색' }).isVisible(), true);
    assert.equal(await leader.evaluate(() => performance.timeOrigin), workspaceDocument);
  } finally {
    releaseAccount.resolve();
  }
  await heading(leader, '내 팀').waitFor();
  await leader.getByRole('link', { name: /데이터베이스 스터디/ }).click();
  await heading(leader, '데이터베이스 스터디').waitFor();
  assert.equal(await leader.evaluate(() => performance.timeOrigin), workspaceDocument);

  const startedSession = Promise.withResolvers();
  const allowSession = Promise.withResolvers();
  const startedTeam = Promise.withResolvers();
  const allowTeam = Promise.withResolvers();
  await leader.route('**/api/me', async route => {
    startedSession.resolve();
    await allowSession.promise;
    await route.continue();
  }, { times: 1 });
  const readTeamUrl = address + '/api' + new URL(team).pathname;
  await leader.route(readTeamUrl, async route => {
    startedTeam.resolve();
    await allowTeam.promise;
    await route.continue();
  }, { times: 1 });
  try {
    await leader.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
    await startedSession.promise;
    assert.equal(await heading(leader, '데이터베이스 스터디').isVisible(), true);
    assert.equal(await leader.getByText('화면을 준비하고 있어요.', { exact: true }).isVisible(), false);
    allowSession.resolve();
    await startedTeam.promise;
    assert.equal(await heading(leader, '데이터베이스 스터디').isVisible(), true);
    assert.equal(await leader.getByText('팀을 불러오고 있어요.', { exact: true }).isVisible(), false);
  } finally {
    allowSession.resolve();
    allowTeam.resolve();
  }
  console.log('PASS returning to a visible tab preserves the loaded team during slow session and team checks');
  console.log('PASS desktop create, keyboard focus, empty input, lost response and idempotent retry');

  await leader.getByRole('button', { name: '멤버 초대', exact: true }).click();
  await leader.getByRole('button', { name: '초대 링크 발급' }).click();
  const link = leader.getByRole('textbox', { name: '공유할 초대 링크' });
  const invite = await link.inputValue();
  await leader.getByRole('button', { name: '링크 복사' }).click();
  await leader.getByText(/직접 복사해 주세요/).waitFor();
  assert.equal(await link.evaluate(input => input.selectionStart === 0 && input.selectionEnd === input.value.length), true);
  await leader.screenshot({ path: resolve(output, '02-leader-invite.png'),
    mask: [link, leader.getByRole('img', { name: '팀 초대 QR 코드' })], maskColor: '#d5ddd4' });
  await leader.evaluate(() => Reflect.deleteProperty(navigator, 'clipboard'));
  await leader.context().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: address });
  await leader.getByRole('button', { name: '링크 복사' }).click();
  await leader.getByRole('status').filter({ hasText: '초대 링크를 복사했어요' }).waitFor();
  assert.equal(await leader.evaluate(() => navigator.clipboard.readText()) === invite, true);

  const member = await page({ width: 390, height: 844 });
  await openLink(member, invite);
  await heading(member, '팀 초대').waitFor();
  await signIn(member, 'b');
  await heading(member, '팀 초대').waitFor();
  await member.getByText(/계정으로 참여합니다/).waitFor();
  assert.equal(new URL(member.url()).pathname, '/invite');
  assert.equal(new URL(member.url()).hash, '');
  assert.equal(await member.evaluate(() => Object.keys(sessionStorage).includes('shareroom:pending-invite')), true);
  await member.screenshot({ path: resolve(output, '03-invite-accept-mobile.png') });
  await member.getByRole('button', { name: '초대 수락' }).click();
  await heading(member, '데이터베이스 스터디').waitFor();
  assert.equal(await member.evaluate(() => Object.keys(sessionStorage).includes('shareroom:pending-invite')), false);
  assert.equal(await member.getByRole('button', { name: '초대 링크 발급' }).count(), 0);
  assert.equal(await member.evaluate(() => document.documentElement.scrollWidth), 390);
  await member.getByText('내 준비 확인 방법', { exact: true }).click();
  await member.getByRole('region', { name: '시작 안내' }).getByRole('link', { name: '고객센터' }).waitFor();
  await member.screenshot({ path: resolve(output, '04-member-home-mobile.png') });
  await member.getByRole('button', { name: '안내 건너뛰기' }).click();
  await heading(member, '현재 회차').waitFor();
  await openLink(member, invite);
  await member.getByRole('button', { name: '초대 수락' }).click();
  await heading(member, '데이터베이스 스터디').waitFor();
  console.log('PASS mobile OIDC return, fragment removed, explicit acceptance and same-account retry');

  const meeting = process.env.SHAREROOM_MEETING_BROWSER_SMOKE === '1'
    ? await (await import('./meeting-browser-smoke.mjs')).exerciseMeetings({
      leader, member, team, address, output, page, signIn, openLink, invite, browser, oidc, allowExternal: tab => externalPopups.add(tab.context()),
    }) : null;

  const today = process.env.SHAREROOM_TODAY_BROWSER_SMOKE === '1'
    ? await (await import('./today-browser-smoke.mjs')).exerciseToday({ leader, member, team, address, oidc, output, page, signIn })
    : null;

  const outsider = await page({ width: 390, height: 844 });
  await outsider.goto(team);
  await signIn(outsider, 'c');
  await heading(outsider, '팀을 열 수 없어요').waitFor();
  assert.equal(outsider.url(), team);
  assert.equal(await heading(outsider, '데이터베이스 스터디').count(), 0);
  await outsider.goto(address + '/invite');
  await outsider.getByRole('alert').filter({ hasText: '링크 전체를 복사해' }).waitFor();
  assert.equal(await outsider.getByRole('button', { name: '초대 수락' }).count(), 0);
  await openLink(outsider, invite);
  await outsider.getByRole('button', { name: '초대 수락' }).click();
  await outsider.getByRole('alert').filter({ hasText: '이미 사용한 초대' }).waitFor();
  assert.equal(await outsider.evaluate(() => Object.keys(sessionStorage).includes('shareroom:pending-invite')), false);

  await leader.reload();
  await leader.getByRole('button', { name: '멤버 바로가기', exact: true }).click();
  const remove = leader.getByRole('button', { name: '김가을 멤버 제외' });
  await remove.click();
  await leader.getByRole('dialog').waitFor();
  assert.equal(await leader.getByRole('button', { name: '돌아가기' }).evaluate(button => button === document.activeElement), true);
  await leader.keyboard.press('Escape');
  await leader.getByRole('dialog').waitFor({ state: 'hidden' });
  assert.equal(await remove.evaluate(button => button === document.activeElement), true);
  await remove.click();
  await leader.getByRole('dialog').getByRole('button', { name: '멤버 제외' }).click();
  await leader.getByRole('status').filter({ hasText: '멤버를 제외했어요' }).waitFor();
  if (meeting) {
    await meeting.checkRevokedView(member);
    await member.goto(team);
  } else await member.reload();
  await heading(member, '팀을 열 수 없어요').waitFor();
  assert.equal(await heading(member, '팀을 열 수 없어요').evaluate(element => element === document.activeElement), true);
  await member.screenshot({ path: resolve(output, '05-access-denied-mobile.png') });
  await member.getByRole('link', { name: '팀 목록으로' }).click();
  await member.getByText(/아직 참여 중인 팀이 없어요/).waitFor();
  if (today) await today.checkRemoved(member);

  await leader.getByRole('button', { name: '초대 링크 발급' }).click();
  const revoked = await link.inputValue();
  await leader.getByRole('button', { name: '초대 취소' }).click();
  await leader.getByRole('dialog').getByRole('button', { name: '초대 취소' }).click();
  await leader.getByRole('status').filter({ hasText: '초대 링크를 취소했어요' }).waitFor();
  await openLink(member, revoked);
  await member.getByRole('button', { name: '초대 수락' }).click();
  await member.getByRole('alert').filter({ hasText: '만료됐거나 취소됐어요' }).waitFor();

  await leader.getByRole('button', { name: '초대 링크 발급' }).click();
  const expired = await link.inputValue();
  const detailApi = '/api' + new URL(team).pathname;
  const info = await (await leader.request.get(address + detailApi)).json();
  await expire('invitation', info.activeInvitationId);
  await openLink(member, expired);
  await member.getByRole('button', { name: '초대 수락' }).click();
  await member.getByRole('alert').filter({ hasText: '만료됐거나 취소됐어요' }).waitFor();
  assert.equal(invitePosts.at(-1), 410);
  await leader.reload();
  await leader.getByRole('button', { name: '멤버 바로가기', exact: true }).click();
  console.log('PASS outsider 404, used, revoked and expired links, role controls, keyboard dismissal and revocation');

  await leader.getByRole('button', { name: '초대 링크 발급' }).click();
  const freshInvite = await link.inputValue();
  await openLink(member, freshInvite);
  await member.getByRole('button', { name: '초대 수락' }).click();
  await heading(member, '데이터베이스 스터디').waitFor();
  await member.getByRole('button', { name: '멤버', exact: true }).click();
  await member.getByRole('button', { name: '팀 탈퇴' }).click();
  await member.getByRole('dialog').getByRole('button', { name: '팀 탈퇴' }).click();
  await member.getByText(/아직 참여 중인 팀이 없어요/).waitFor();
  if (today) await today.checkRemoved(member);

  await leader.reload();
  await leader.getByRole('button', { name: '멤버 바로가기', exact: true }).click();
  const issueUrl = address + detailApi + '/invitations';
  await leader.route(issueUrl, route => {
    const headers = route.request().headers();
    delete headers['x-csrf-token'];
    return route.continue({ headers });
  }, { times: 1 });
  const csrfFailure = leader.waitForResponse(response => response.url() === issueUrl && response.status() === 403);
  await leader.getByRole('button', { name: '초대 링크 발급' }).click();
  await csrfFailure;
  await leader.getByRole('alert').filter({ hasText: '요청을 확인하지 못했어요' }).waitFor();
  await leader.getByRole('button', { name: '초대 링크 발급' }).click();
  const racingInvite = await link.inputValue();
  await Promise.all([openLink(member, racingInvite), openLink(outsider, racingInvite)]);
  const start = invitePosts.length;
  const contenders = [member, outsider];
  const acceptResponses = contenders.map(tab => tab.waitForResponse(response =>
    new URL(response.url()).pathname === '/api/invitations/accept' && response.request().method() === 'POST'));
  await Promise.all(contenders.map(tab => tab.getByRole('button', { name: '초대 수락' }).click()));
  const results = await Promise.all(acceptResponses);
  assert.deepEqual(invitePosts.slice(start).sort(), [200, 409]);
  const winner = results[0].status() === 200 ? member : outsider;
  const loser = winner === member ? outsider : member;
  await heading(winner, '데이터베이스 스터디').waitFor();
  await loser.getByRole('alert').filter({ hasText: '이미 사용한 초대' }).waitFor();
  if (winner === outsider) {
    await leader.reload();
    await leader.getByRole('button', { name: '멤버 바로가기', exact: true }).click();
    await leader.getByRole('button', { name: '정겨울 멤버 제외' }).click();
    await leader.getByRole('dialog').getByRole('button', { name: '멤버 제외' }).click();
    await leader.getByRole('status').filter({ hasText: '멤버를 제외했어요' }).waitFor();
  }
  console.log('PASS two-account concurrent acceptance and recovery after a rejected CSRF token');

  await member.bringToFront();
  await member.goto(team);
  await heading(member, winner === member ? '데이터베이스 스터디' : '팀을 열 수 없어요').waitFor();
  if (today) await today.leaveDraft(member);
  // A late JDBC session save by an in-flight page read can undo the test's expiry.
  await member.waitForLoadState('networkidle');
  await expire('session', 'b');
  if (today) await member.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  else await member.reload();
  await member.getByRole('alert').filter({ hasText: '로그인 시간이 만료됐어요' }).waitFor();
  if (today) {
    await signIn(member, 'c');
    await today.checkAccountSwitch(member);
  }

  externalPopups.add(leader.context());
  const otherLeaderTab = await leader.context().newPage();
  otherLeaderTab.setDefaultTimeout(12_000);
  await otherLeaderTab.goto(team);
  await heading(otherLeaderTab, '데이터베이스 스터디').waitFor();
  await leader.getByRole('button', { name: '로그아웃' }).click();
  await leader.getByText('로그아웃했어요.').waitFor();
  await otherLeaderTab.getByRole('link', { name: 'Google로 로그인' }).waitFor();
  assert.equal(await heading(otherLeaderTab, '데이터베이스 스터디').count(), 0);
  await otherLeaderTab.close();
  await signIn(leader, 'c');
  await heading(leader, '정겨울님, 안녕하세요.').waitFor();
  await leader.goto(team);
  await heading(leader, '팀을 열 수 없어요').waitFor();
  assert.equal(await heading(leader, '박여름님, 안녕하세요.').count(), 0);
  assert.equal(await heading(leader, '데이터베이스 스터디').count(), 0);
  if (meeting) await meeting.checkDenied(leader);
  if (process.env.SHAREROOM_PUSH_BROWSER_SMOKE === '1') {
    await (await import('./push-browser-smoke.mjs')).exercisePush({ page, signIn, expire, address, oidc, output });
  }
  if (process.env.SHAREROOM_PREPARATION_BROWSER_SMOKE === '1') {
    await (await import('./preparation-browser-smoke.mjs')).exercisePreparationAddition({ page, signIn, expire, address, output });
  }
  if (process.env.SHAREROOM_REPEAT_PILOT_SMOKE === '1') {
    const { exerciseRepeatPilot } = await import('./repeat-pilot-browser-smoke.mjs');
    await exerciseRepeatPilot({ page, signIn, address, output, allowExternal: tab => externalPopups.add(tab.context()) });
  }
  if (process.env.SHAREROOM_SETTINGS_BROWSER_SMOKE === '1') {
    const { exerciseSettings } = await import('./settings-browser-smoke.mjs');
    await exerciseSettings({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_PLANNER_BROWSER_SMOKE === '1') {
    const { exercisePlanner } = await import('./planner-browser-smoke.mjs');
    await exercisePlanner({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_ROUTINE_BROWSER_SMOKE === '1') {
    const { exerciseRoutines } = await import('./routine-browser-smoke.mjs');
    await exerciseRoutines({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_SHARE_TASK_BROWSER_SMOKE === '1') {
    const { exerciseTaskSharing } = await import('./task-share-browser-smoke.mjs');
    await exerciseTaskSharing({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_MEETING_COORDINATION_SMOKE === '1') {
    const { exerciseMeetingCoordination } = await import('./meeting-coordination-browser-smoke.mjs');
    await exerciseMeetingCoordination({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_VERSIONED_MATERIALS_SMOKE === '1') {
    const { exerciseVersionedMaterials } = await import('./versioned-materials-browser-smoke.mjs');
    await exerciseVersionedMaterials({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_MEETING_DRAFTS_SMOKE === '1') {
    const { exerciseMeetingDrafts } = await import('./meeting-drafts-browser-smoke.mjs');
    await exerciseMeetingDrafts({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_LIVE_MEETING_SMOKE === '1') {
    const { exerciseLiveMeeting } = await import('./live-meeting-browser-smoke.mjs');
    await exerciseLiveMeeting({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_CONNECTED_PLANNER_SMOKE === '1') {
    const { exerciseConnectedPlanner } = await import('./connected-planner-browser-smoke.mjs');
    await exerciseConnectedPlanner({ page, signIn, address, output, allowExternal: tab => externalPopups.add(tab.context()) });
  }
  if (mediaSmoke) {
    const { exerciseMeetingMedia } = await import('./meeting-media-browser-smoke.mjs');
    await exerciseMeetingMedia({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_BILLING_BROWSER_SMOKE === '1') {
    const { exerciseBilling } = await import('./billing-browser-smoke.mjs');
    await exerciseBilling({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_AI_BROWSER_SMOKE === '1') {
    const { exerciseAiReview }=await import('./ai-review-browser-smoke.mjs');
    await exerciseAiReview({page,signIn,address,output});
  }
  if (process.env.SHAREROOM_TEAM_NOTICE_SMOKE === '1') {
    const { exerciseTeamNoticePolicy } = await import('./team-notice-policy-browser-smoke.mjs');
    await exerciseTeamNoticePolicy({ page, signIn, address, oidc, output });
  }
  if (process.env.SHAREROOM_NOTICE_BROWSER_SMOKE === '1') {
    const { exerciseNotices } = await import('./notice-browser-smoke.mjs');
    await exerciseNotices({ page, signIn, address, output });
  }
  if (process.env.SHAREROOM_SUPPORT_BROWSER_SMOKE === '1') {
    const { exerciseSupport } = await import('./support-browser-smoke.mjs');
    await exerciseSupport({ page, signIn, address, oidc, output });
  }
  if (process.env.SHAREROOM_ENTITLEMENTS_BROWSER_SMOKE === '1') {
    const { exerciseEntitlements } = await import('./entitlements-browser-smoke.mjs');
    await exerciseEntitlements({ page, signIn, address, oidc, output });
  }
  if (process.env.SHAREROOM_DATA_BROWSER_SMOKE === '1') {
    const { exerciseDataRequests } = await import('./data-browser-smoke.mjs');
    await exerciseDataRequests({ page, signIn, address, output });
  }
  assert.deepEqual(errors, []);
  assert.deepEqual(unexpectedTabs, [], 'Team navigation must stay in each existing browser tab.');
  console.log('PASS rejoin, self-leave, session expiry and OIDC account switch denying the prior team address');
  console.log('PASS team navigation did not open extra tabs in the desktop or mobile browser contexts');
  }
} catch (error) {
  console.error(error);
  throw error;
} finally {
  await browser.close();
  server.closeAllConnections();
  await new Promise(resolve => server.close(resolve));
}
