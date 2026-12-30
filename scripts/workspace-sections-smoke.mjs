// node scripts/workspace-sections-smoke.mjs <playwright-core/index.mjs> <output> [--webkit]
import assert from 'node:assert/strict';
import { pathToFileURL } from 'node:url';
import { resolve, sep } from 'node:path';
import { mkdir, writeFile } from 'node:fs/promises';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]), dist = resolve('frontend/dist');
await mkdir(out, {recursive: true});
const origin = 'https://qa.invalid';
const id = n => '11111111-1111-4111-8111-' + String(n).padStart(12, '0');
const account = { id: id(101), displayName: '하루', today: '2026-12-31', timeZone: 'Asia/Seoul' };
const path = '/teams/' + id(1), api = '/api' + path;
const current = { id: id(10), title: '주간 모임', teamId: id(1), status: 'SCHEDULED', version: 1, startsAt: '2027-01-01T01:00:00Z' };
const preparations = Array.from({length: 7}, (_, i) => ({ id: id(20 + i), title: '준비 ' + i, dueKind: 'MEETING_START',
  assigneeMembershipId: id(2), dueAt: current.startsAt, version: 1 }));
const recent = Array.from({length: 10}, (_, i) => ({...current, id: id(30 + i), status: 'COMPLETED', title: '지난 모임 ' + i}));
const browser = await (process.argv.includes('--webkit') ? webkit.launch() : chromium.launch({channel: 'chrome'}));
const rows = [];
try {
  for (const [width, height] of [[320, 640], [390, 844], [768, 1024], [1366, 900]]) {
    const page = await browser.newPage({viewport: {width, height}, serviceWorkers: 'block', locale: 'ko-KR'});
    const errors = [], writes = [];
    let role = 'LEADER', populated = false;
    const row = {width, height};
    page.on('pageerror', error => errors.push(error.message));
    page.setDefaultTimeout(6500);
    await page.context().addCookies([{name: 'sr_analytics_v1', value: 'no', url: origin}]);
    await page.context().routeWebSocket('**/*', ws => ws.close());
    await page.route('**/*', route => {
      const req = route.request(), url = new URL(req.url()), key = url.pathname;
      if (url.origin !== origin) return route.abort();
      if (req.method() !== 'GET') {
        writes.push(key);
        return route.abort();
      }
      if (req.isNavigationRequest() || /^\/(assets|icons)\//.test(key)) {
        const file = resolve(dist, req.isNavigationRequest() ? 'index.html' : key.slice(1));
        assert(file.startsWith(dist + sep));
        return route.fulfill({path: file});
      }
      const team = {id: id(1), role, name: '독서 모임'};
      const members = [{accountId: account.id, membershipId: id(2), role, displayName: account.displayName}];
      if (role === 'MEMBER') members.push({accountId: id(102), membershipId: id(3), role: 'LEADER', displayName: '가을'});
      const data = {
        '/api/me': account, '/api/teams': {items: [team]},
        '/api/inbox/unread-count': {viewer: account.id, notices: 0, interactions: 0},
        '/api/csrf': {viewer: account.id, headerName: 'X-CSRF-TOKEN', token: 'mock'},
        [api]: {team, members, activeInvitationId: null},
        [api + '/meetings']: populated ? {current, recent} : {current: null, recent: []},
        [api + '/meetings/' + current.id]: {meeting: current, materials: [], preparations, reminderEnabled: false},
        [api + '/board']: {today: account.today, links: [], goals: [], cheers: []},
        [api + '/entitlement']: {teamId: team.id, plan: 'FREE', historyDepth: 10, searchEnabled: false},
        [api + '/billing']: {status: 'NONE', history: []},
        [api + '/notice-preferences/me']: {policy: {scope: 'ALL'}, preferences: {}},
      };
      return route.fulfill({json: data[key] ?? {items: [], viewer: account.id}});
    });
    const show = (name, sub = false) => page.locator((sub ? '.view-sections' : '.view-choices') +
      ' button[data-view="' + name + '"]').click();
    const button = name => page.getByRole('button', {name, exact: true});
    const mode = page.locator('.team-section-mode');
    const measure = async () => {
      await page.evaluate(() => document.fonts.ready);
      return page.evaluate(() => {
        if (document.documentElement.scrollWidth > innerWidth) throw Error('horizontal overflow');
        return {height: document.documentElement.scrollHeight,
          cards: [...document.querySelectorAll('.team-hub .team-card')].filter(el => el.getClientRects().length).length};
      });
    };
    await page.goto(origin + path);
    await button('첫 회차 만들기').waitFor();
    assert.equal(await page.locator('#team-invites').isVisible(), false);
    assert.equal(await page.locator('#recent-meetings').isVisible(), width > 640);
    row.grouped = await measure();
    assert.equal(await mode.isVisible(), width > 640);
    await button('멤버 초대').click();
    await page.locator('#team-invites').waitFor();
    await show('알림 설정');
    await show('팀 설정', true);
    const name = page.locator('#team-settings-name');
    await name.fill('이름 초안');
    await show('회차');
    await button('첫 회차 만들기').click();
    const field = page.getByRole('textbox', {name: '회차 제목', exact: true});
    await field.fill('회차 초안');
    await show('알림 설정');
    await show('팀 설정', true);
    assert.equal(await name.inputValue(), '이름 초안');
    await show('회차');
    if (width > 640) {
      const before = await measure();
      await mode.click();
      await name.waitFor();
      row.expanded = await measure();
      assert(row.expanded.height > before.height && row.expanded.cards > before.cards);
      await mode.click();
      await name.waitFor({state: 'hidden'});
    }
    await field.waitFor();
    assert.equal(await field.inputValue(), '회차 초안');
    await page.goto(origin + path + '#team-settings');
    await name.waitFor();
    await page.goto(origin + path + '#team-invites');
    await page.locator('#team-invites').waitFor();
    role = 'MEMBER';
    await page.reload();
    await page.locator('#current-meeting').waitFor();
    assert.equal(await page.locator('#team-invites, #team-settings-name').count(), 0);
    await page.goto(origin + path + '#team-settings');
    await page.locator('#current-meeting').waitFor();
    assert.equal(await page.locator('#team-invites, #team-settings-name').count(), 0);
    populated = true;
    await page.reload();
    await button('전체 7개 보기').waitFor();
    const items = page.locator('.meeting-hero-preparations li:visible');
    assert.equal(await items.count(), 4);
    await button('전체 7개 보기').click();
    assert.equal(await items.count(), 7);
    await page.locator('.meeting-hero-preparations button[aria-expanded=true]').first().click();
    assert.equal(await items.count(), 4);
    await show('지난 회차', true);
    await button('전체 10개 보기').click();
    assert.equal(await page.locator('.meeting-home-grid .team-row-link:visible').count(), 10);
    await measure();
    assert.deepEqual(errors, []);
    assert.deepEqual(writes, []);
    rows.push(row);
    console.log('PASS sections, drafts, role, links, previews', JSON.stringify(row));
    await page.close();
  }
  await writeFile(resolve(out, 'sections.json'), JSON.stringify(rows, null, 2));
} finally {
  await browser.close();
}
