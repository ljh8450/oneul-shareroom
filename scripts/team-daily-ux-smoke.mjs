// node scripts/team-daily-ux-smoke.mjs <playwright-core/index.mjs> <output directory>
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const browser = await chromium.launch({ channel: 'chrome' });
const origin = 'https://qa.invalid';
const id = n => '11111111-1111-4111-8111-' + String(n).padStart(12, '0');
const team = { id: id(1), role: 'LEADER', name: '월요 독서 모임' };
const members = ['봄', '여름'].map((displayName, i) => ({
  displayName, membershipId: id(2 + i), accountId: id(4 + i), role: i ? 'MEMBER' : 'LEADER',
}));
const current = { id: id(6), teamId: team.id, title: '책 이야기', status: 'UNSCHEDULED', startsAt: null, version: 1 };
const recent = [
  { ...current, id: id(7), status: 'COMPLETED', startsAt: '2026-12-20T15:30:00Z', completedAt: '2026-12-21T01:00:00Z' },
  { ...current, id: id(8), status: 'COMPLETED', completedAt: '2026-12-14T01:00:00Z' },
  { ...current, id: id(9), status: 'CANCELED' },
];
const preparations = ['발표 준비', '토론 질문', '첫 장 읽기'].map((title, i) => ({
  title, id: id(10 + i), assigneeMembershipId: members[i]?.membershipId ?? null,
  dueKind: 'MEETING_START', dueAt: null, version: 1,
}));
const teamPath = '/teams/' + team.id;
const path = teamPath + '/meetings/' + current.id;
try {
  for (const width of [320, 390, 1280]) {
    const page = await browser.newPage({ viewport: { width, height: 844 }, serviceWorkers: 'block' });
    page.setDefaultTimeout(4500);
    await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
    const errors = [], writes = [];
    page.on('pageerror', error => errors.push(error.message));
    let viewer = members[1];
    await page.route('**/*', route => {
      const req = route.request(), url = new URL(req.url()), p = url.pathname;
      if (url.origin !== origin) return route.abort();
      if (req.isNavigationRequest() || p.startsWith('/assets/') || p.startsWith('/icons/')) {
        return route.fulfill({ path: resolve('frontend/dist', req.isNavigationRequest() ? 'index.html' : p.slice(1)) });
      }
      if (req.method() === 'POST' && p.startsWith('/api' + teamPath)) {
        writes.push(req.postDataJSON());
        return route.fulfill({ status: 400, json: { code: 'VALIDATION_FAILED' } });
      }
      const data = {
        '/api/me': { id: viewer.accountId, displayName: viewer.displayName, today: '2026-12-26', timeZone: 'Asia/Seoul' },
        '/api/teams': { items: [{ ...team, role: viewer.role }] },
        '/api/csrf': { headerName: 'X-CSRF-TOKEN', token: 'qa' },
        '/api/inbox/unread-count': { viewer: viewer.accountId, notices: 0, interactions: 0 },
        ['/api' + teamPath]: { team: { ...team, role: viewer.role }, members, activeInvitationId: null },
        ['/api' + teamPath + '/meetings']: { current, recent },
        ['/api' + teamPath + '/materials']: { items: [] },
        ['/api' + path]: { meeting: current, materials: [], preparations, reminderEnabled: false },
        ['/api' + path + '/shared-tasks']: { items: [] },
      };
      return route.fulfill({ status: data[p] ? 200 : 404, json: data[p] || {} });
    });
    const button = name => page.getByRole('button', { name, exact: true });
    const shot = async name => {
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
      await page.screenshot({ path: resolve(process.argv[3], name + '-' + width + '.png') });
    };
    const focused = field => field.and(page.locator(':focus')).waitFor();
    await page.goto(origin + '/teams');
    await button('팀 만들기').click();
    const teamName = page.locator('#team-name');
    await focused(teamName);
    await shot('team-create');
    assert.equal(await button('팀 만들기').count(), 0);
    await button('팀 생성').click();
    await focused(teamName);
    await teamName.fill('새 모임');
    await button('닫기').click();
    await focused(button('팀 만들기'));
    await button('팀 만들기').click();
    assert.equal(await teamName.inputValue(), '새 모임');
    await page.goto(origin + teamPath);
    const list = page.locator('.meeting-hero-preparations');
    await list.getByText('발표 준비').waitFor();
    await shot('team-current');
    assert.match(await list.innerText(), /여름 \(나\)/);
    assert.doesNotMatch(await list.innerText(), /봄 \(나\)/);
    if (width < 641) await button('지난 회차').click();
    const history = page.getByRole('region', { name: '지난 회차' });
    await history.waitFor();
    await shot('team-history');
    assert.match(await history.innerText(), /12\. 21\./);
    assert.match(await history.innerText(), /마무리 2026\. 12\. 14\./);
    assert.equal(await history.locator('time').count(), 2);
    viewer = members[0];
    await page.goto(origin + path + '#preparations');
    const details = page.getByRole('region', { name: '회차 준비' });
    await details.getByText('발표 준비').waitFor();
    assert.match(await details.innerText(), /봄 \(나\)/);
    assert.doesNotMatch(await details.innerText(), /여름 \(나\)/);
    await page.goto(origin + path + '/finalize');
    const summary = page.locator('#meeting-summary'), title = page.locator('[data-ai-title]');
    await summary.fill('   ');
    await button('마무리 저장').click();
    await focused(summary);
    await summary.fill('이번 주 요약');
    await button('마무리 저장').click();
    await focused(title);
    await title.fill('읽'.repeat(121));
    assert.match(await title.evaluate(el => el.validationMessage), /120자/);
    await title.fill('  ' + '📚'.repeat(120) + '  ');
    assert.equal(await title.evaluate(el => el.validity.valid), true);
    await title.fill('다음 책');
    if (width < 641) await button('준비').click();
    await button('직접 입력').click();
    const prep = page.getByRole('textbox', { name: /준비 제목/ });
    await prep.fill('   ');
    if (width < 641) await button('요약').click();
    await button('마무리 저장').click();
    await focused(prep);
    assert.deepEqual(writes, []);
    await prep.fill(' 첫 장 읽기 ');
    await button('마무리 저장').click();
    await page.getByRole('form', { name: '회차 마무리' }).getByRole('alert').waitFor();
    assert.equal(writes.length, 1);
    assert.equal(writes[0].nextMeeting.preparations[0].title, '첫 장 읽기');
    assert.equal(await summary.inputValue(), '이번 주 요약');
    assert.equal(await title.inputValue(), '다음 책');
    assert.equal(await prep.inputValue(), ' 첫 장 읽기 ');
    assert.deepEqual(errors, []);
    await page.close();
    console.log('PASS', width, 'team creation, recurring dates, personal labels, invalid fields, save and recovery');
  }
} finally { await browser.close(); }
