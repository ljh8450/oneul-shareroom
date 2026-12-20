// node scripts/meeting-reminders-smoke.mjs <playwright-core/index.mjs> <output> [--webkit] [--before] [--dist=<directory>]
import { pathToFileURL } from 'node:url';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import assert from 'node:assert/strict';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
mkdirSync(out, { recursive: true });
const dist = resolve(process.argv.find(a => a.startsWith('--dist='))?.slice(7) || 'frontend/dist');
const apple = process.argv.includes('--webkit');
const before = process.argv.includes('--before');
const origin = 'https://qa.invalid';
const id = i => '10000000-0000-4000-8000-' + String(i).padStart(12, '0');
const teamPath = '/teams/' + id(1);
const meetingPath = teamPath + '/meetings/' + id(2);
const signature = '2026-12-21T14:40:00Z';
const browser = apple ? await webkit.launch() : await chromium.launch({ channel: 'chrome' });
const results = [], errors = [];
try {
  for (const width of apple ? [390, 320] : [360, 1366]) {
    const mobile = width <= 640;
    const page = await browser.newPage({
      hasTouch: mobile, isMobile: mobile, locale: 'ko-KR', timezoneId: 'America/Los_Angeles',
      viewport: { width, height: mobile ? 844 : 900 }, serviceWorkers: 'block',
      userAgent: apple ? 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1'
        : mobile ? 'Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/145.0.0.0 Mobile Safari/537.36' : undefined,
    });
    await page.clock.setFixedTime(new Date(signature));
    await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
    page.setDefaultTimeout(5500);
    page.on('pageerror', error => errors.push(error.message));
    let role = 'MEMBER', reminderEnabled = false, fail = !before, conflict = false, failSettings = true;
    const meeting = { id: id(2), teamId: id(1), title: '함께 읽은 책 나누기', status: 'SCHEDULED', version: 1,
      startsAt: '2026-12-21T15:05:00Z', callUrl: null };
    let preferences = { sendScheduleChanges: false, includeRolePreparationInReminder: true, notifyAssigneesAfterCloseout: true };
    let policy = { ...preferences, sendScheduleChanges: true, scope: 'MEMBER', notifyAssigneesAfterCloseout: false };
    await page.route('**/*', route => {
      const req = route.request(), url = new URL(req.url()), p = url.pathname;
      const json = (body, status = 200) => route.fulfill({ json: body, status });
      if (url.origin !== origin) return route.abort();
      if (req.isNavigationRequest() || p.startsWith('/assets/') || p.startsWith('/icons/')) {
        return route.fulfill({ path: resolve(dist, req.isNavigationRequest() ? 'index.html' : p.slice(1)) });
      }
      if (p === '/api/me') return json({ id: 'qa', displayName: '민지', today: '2026-12-21', timeZone: 'Asia/Seoul' });
      if (p === '/api/notices') return json({ items: [], unreadCount: 0, nextCursor: null });
      if (p === '/api/interactions') return json({ viewer: 'qa', items: [] });
      if (p === '/api/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'qa' });
      if (p === '/api' + teamPath) return json({
        team: { id: id(1), role, name: '매주 한 권 독서 모임' },
        members: [{ membershipId: id(3), accountId: 'qa', displayName: '민지', role },
          { membershipId: id(4), accountId: id(5), displayName: '지우', role: role === 'MEMBER' ? 'LEADER' : 'MEMBER' }],
        activeInvitationId: null,
      });
      if (p.endsWith('/notice-preferences/me')) {
        if (req.method() === 'PUT') {
          if (failSettings) { failSettings = false; return json({}, 503); }
          preferences = req.postDataJSON();
        }
        return json({ policy, preferences });
      }
      if (p.endsWith('/notice-policy')) { policy = req.postDataJSON(); return json(policy); }
      if (p === '/api' + teamPath + '/meetings') return json({ current: meeting, recent: [] });
      if (p === '/api' + meetingPath) return json({ meeting, materials: [], preparations: [], reminderEnabled });
      if (p === '/api' + meetingPath + '/reminder') {
        if (fail) { fail = false; return json({}, 503); }
        if (conflict) { meeting.status = 'CANCELED'; return json({ code: 'INVALID_MEETING_STATE' }, 409); }
        reminderEnabled = req.postDataJSON().enabled;
        return json({ enabled: reminderEnabled });
      }
      if (p.endsWith('/board')) return json({ goals: [], links: [], cheers: [], today: '2026-12-21' });
      if (p.includes('entitlement')) return json({ searchEnabled: false, auditHistoryEnabled: false });
      if (/materials|shared-tasks|availability|live-stages|templates/.test(p)) return json({ items: [], viewer: 'qa', nextCursor: null });
      return json({}, 503);
    });
    const shot = async name => {
      await page.mouse.move(0, 0);
      await page.waitForTimeout(170);
      await page.screenshot({ path: resolve(out, name + '-' + width + '.png'), animations: 'disabled' });
      const check = await page.evaluate(() => {
        const title = document.querySelector('.team-auto-notice h2');
        return { overflow: document.documentElement.scrollWidth - innerWidth,
          top: title?.getBoundingClientRect().top, focused: !!title && document.activeElement === title };
      });
      results.push({ width, name, ...check });
      assert.equal(check.overflow, 0, name + ' ' + width);
      if (name === 'settings') {
        assert.ok(check.top >= 56 && check.top < 400, JSON.stringify(check));
        assert.ok(check.focused);
        if (mobile) assert.ok(await page.locator('.team-auto-notice form button').first().evaluate(button =>
          button.getBoundingClientRect().bottom < document.querySelector('.workspace-nav').getBoundingClientRect().top));
      }
    };
    const area = page.getByRole('region', { name: '회차 알림' });
    const enable = area.getByRole('button', { name: '회차 알림 켜기' });
    const disable = area.getByRole('button', { name: '회차 알림 끄기' });
    const open = () => page.goto(origin + meetingPath);
    await open();
    await enable.waitFor();
    if (!before) {
      await area.getByText('2026-12-21 23:55 서울').waitFor();
      await enable.press('Enter');
      await area.getByRole('alert').waitFor();
      assert.equal(reminderEnabled, false);
      assert.ok(await enable.evaluate(button => document.activeElement === button));
    }
    await enable.press('Enter');
    await disable.waitFor();
    assert.equal(reminderEnabled, true);
    assert.ok(await disable.evaluate(button => document.activeElement === button));
    await area.getByRole('link', { name: '알림 설정', exact: true }).waitFor();
    await shot('meeting-on');
    if (before) { await page.close(); continue; }
    if (apple) await area.getByText('홈 화면에 추가한 앱에서 알림을 켜세요.').waitFor();
    await area.getByRole('link', { name: '팀 자동 안내' }).click();
    const mine = page.getByRole('form', { name: '내 자동 안내' });
    const admin = page.getByRole('form', { name: '팀 안내 정책' });
    await mine.getByText(/현재 받는 안내 1개/).waitFor();
    assert.equal(await admin.count(), 0);
    await shot('settings');
    await mine.getByLabel('확정 일정 변경·취소', { exact: true }).check();
    await mine.getByText('· 저장 전', { exact: true }).waitFor();
    const save = mine.getByRole('button', { name: '내 수신 설정 저장' });
    await save.click();
    await mine.getByRole('alert').waitFor();
    assert.equal(preferences.sendScheduleChanges, false);
    await save.click();
    await mine.getByText(/현재 받는 안내 2개/).waitFor();
    assert.equal(await mine.getByText('· 수신 중', { exact: true }).count(), 2);
    await mine.getByText('· 팀 정책 꺼짐', { exact: true }).waitFor();
    await shot('saved');
    role = 'LEADER';
    await page.reload();
    await mine.getByText(/현재 받는 안내 0개/).waitFor();
    await admin.getByLabel('적용 범위').selectOption('ALL');
    await admin.getByRole('button', { name: '팀 정책 저장' }).click();
    await admin.getByText('팀 안내 정책을 저장했어요.').waitFor();
    await mine.getByText(/현재 받는 안내 2개/).waitFor();
    await shot('leader');
    role = 'MEMBER';
    meeting.status = 'UNSCHEDULED';
    meeting.startsAt = null;
    await open();
    await area.getByText('시작 시각이 확정되면 알림을 예약해요.').waitFor();
    meeting.status = 'SCHEDULED';
    meeting.startsAt = '2026-12-21T14:45:00Z';
    await page.reload();
    await area.getByText(/시작까지 10분 이내/).waitFor();
    await disable.click();
    await enable.waitFor();
    conflict = true;
    await enable.click();
    await area.getByText(/취소된 회차/).waitFor();
    assert.equal(await enable.count(), 0);
    await shot('canceled');
    meeting.status = 'SCHEDULED';
    await page.reload();
    await area.getByText(/시작까지 10분 이내/).waitFor();
    await page.clock.setFixedTime(new Date(meeting.startsAt));
    await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
    await area.getByText(/이미 시작했거나 종료/).waitFor();
    assert.equal(await enable.count(), 0);
    await page.close();
    console.log('PASS', width, 'KST, reminder, team link, consent, role, conflicts and retry');
  }
  assert.deepEqual(errors, []);
} finally {
  writeFileSync(resolve(out,'results.json'), JSON.stringify({ results, errors }, null, 2));
  await browser.close();
}
