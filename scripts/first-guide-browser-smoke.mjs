// node scripts/first-guide-browser-smoke.mjs <playwright-core/index.mjs> <screenshots>
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const browser = await chromium.launch({ channel: 'chrome' });
const origin = 'https://qa.invalid';
const errors = [];
try {
  for (const width of [320, 390, 768, 1440]) {
    let id = 'fresh', claims = 0;
    const claimed = new Set(['existing']);
    const tab = await browser.newPage({ viewport: { width, height: width === 320 ? 640 : 844 }, serviceWorkers: 'block' });
    tab.setDefaultTimeout(4500);
    tab.on('pageerror', e => errors.push(e.message));
    await tab.route('**/*', route => {
      const request = route.request();
      const url = new URL(request.url()), path = url.pathname;
      if (url.origin !== origin) return route.abort();
      if (request.isNavigationRequest() || path.startsWith('/assets/')) {
        return route.fulfill({ path: resolve('frontend/dist', path.startsWith('/assets/') ? path.slice(1) : 'index.html') });
      }
      if (path === '/api/me') return route.fulfill({ json: { id, displayName: '은하', today: '2026-12-14',
        timeZone: 'Asia/Seoul', guidePending: !claimed.has(id), aiUsage: id === 'stats' } });
      if (path === '/api/csrf') return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: 'test' } });
      if (path === '/api/me/first-guide') {
        assert.equal(request.method(), 'POST');
        assert.equal(request.headers()['x-csrf-token'], 'test');
        claims++;
        if (id === 'offline') return route.fulfill({ status: 503, json: {} });
        const allowed = !claimed.has(id) && id !== 'other-tab';
        claimed.add(id);
        return route.fulfill({ json: allowed });
      }
      if (path === '/api/teams') return route.fulfill({ json: { items: [] } });
      return route.fulfill({ status: 404, json: {} });
    });
    const button = name => tab.getByRole('button', { name, exact: true });
    const welcome = tab.getByRole('region', { name: '첫 이용 안내' });
    const guide = tab.getByRole('dialog', { name: '기능별 이용 안내' });
    const open = button('이용 방법 보기');
    const choose = name => width <= 640
      ? guide.getByRole('combobox').selectOption(name) : button(name).click();
    const snap = async name => {
      await tab.screenshot({ path: resolve(process.argv[3], name + '-' + width + '.png') });
      assert.equal(await tab.evaluate(() => document.documentElement.scrollWidth), width);
      if (await guide.isVisible()) assert.equal(await guide.locator('.guide-scroll').evaluate(e => e.scrollWidth <= e.clientWidth), true);
    };
    await tab.goto(origin);
    await button('거절').click();
    await welcome.waitFor();
    assert.equal(await welcome.locator('p').textContent(), '나의 계획부터 우리의 약속까지 오늘 하루를 함께하는 플래너');
    await snap('first');
    await open.click();
    await guide.waitFor();
    await snap('guide');
    for (const name of ['오늘 계획', '모임 참여', '업무와 응원', '통화와 발표', '친구 채팅', '채팅과 자료',
      '팀 운영', 'AI 초안', '알림과 설치', '계정과 내 데이터', '고객센터']) {
      await choose(name);
      await guide.getByRole('heading', { name, exact: true }).waitFor();
      if (name === '친구 채팅') {
        const steps = guide.getByRole('listitem').filter({ hasText: '친구에게 응원해요' });
        await steps.getByText(/알림함.*채팅에는 남지 않아요.*푸시/).waitFor();
      }
      if (name === '모임 참여') await guide.getByText(/친구 채팅에서 팀 초대장을/).waitFor();
      if (name === '팀 운영') await guide.getByText(/친구를 고르거나 링크와 QR/).waitFor();
      assert.ok(await guide.getByRole('listitem').count() >= 2);
    }
    assert.equal(await guide.getByText('서비스 운영', { exact: true }).count(), 0);
    const search = guide.getByRole('searchbox');
    await search.fill('없는단어');
    await guide.getByText(/결과가 없어요/).waitFor();
    await search.fill('팀 주소');
    await guide.getByText('다른 팀과 연결해요').waitFor();
    await tab.keyboard.press('Escape');
    await welcome.waitFor({ state: 'detached' });
    await tab.reload({ waitUntil: 'networkidle' });
    assert.equal(await welcome.count(), 0);
    assert.equal(claims, 1);
    id = 'existing';
    await tab.goto(origin + '/profile');
    if (width <= 640) await button('도움말').click();
    await open.click();
    assert.equal(claims, 1);
    await choose('고객센터');
    await guide.getByRole('link', { name: /고객센터 열기/ }).click();
    await tab.waitForURL(origin + '/support');
    id = 'invited';
    await tab.goto(origin + '/invite#token=' + 'a'.repeat(40));
    await welcome.getByText(/초대받은 팀/).waitFor();
    await welcome.getByText(/계정을 확인하고 초대를 수락하세요/).waitFor();
    await open.click();
    await guide.getByRole('heading', { name: '모임 참여' }).waitFor();
    await button('닫기').click();
    await button('초대 수락').waitFor();
    assert.equal(tab.url(), origin + '/invite');
    id = 'stats';
    await tab.goto(origin);
    await open.click();
    await choose('서비스 운영');
    await guide.getByText('AI 호출 통계', { exact: true }).waitFor();
    assert.equal(await guide.getByText('역할 관리').count(), 0);
    id = 'skip';
    await tab.goto(origin);
    await button('건너뛰기').click();
    await welcome.waitFor({ state: 'detached' });
    for (const next of ['skip', 'offline', 'other-tab']) {
      id = next;
      await tab.goto(origin, { waitUntil: 'networkidle' });
      assert.equal(await welcome.count(), 0);
      await tab.getByRole('heading', { name: '오늘', exact: true }).waitFor();
    }
    assert.equal(claims, 6);
    await tab.close();
    console.log('PASS', width, 'welcome, 11 topics, search, profile, invite, roles, skip, race, offline');
  }
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
