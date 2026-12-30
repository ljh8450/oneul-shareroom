// node scripts/home-browser-smoke.mjs <playwright-core/index.mjs>
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const browser = await chromium.launch({ channel: 'chrome' });
const origin = 'https://qa.invalid';
const token = 'a'.repeat(40);
const team = { id: '11111111-1111-4111-8111-111111111111', name: '테스트 팀', role: 'MEMBER' };
const errors = [];
try {
  for (const width of [390, 1440]) {
    const tab = await browser.newPage({ viewport: { width, height: 844 }, serviceWorkers: 'block' });
    tab.setDefaultTimeout(5000);
    tab.on('pageerror', e => errors.push(e.message));
    let signedIn = false, accepted = null;
    await tab.route('**/*', route => {
      const request = route.request();
      const url = new URL(request.url()), path = url.pathname;
      if (url.origin !== origin) return route.abort();
      if (path === '/oauth2/authorization/google') {
        signedIn = true;
        return route.fulfill({ contentType: 'text/html', body: '<script>location.replace("/")</script>' });
      }
      if (request.isNavigationRequest() || path.startsWith('/assets/')) {
        return route.fulfill({ path: resolve('frontend/dist', request.isNavigationRequest() ? 'index.html' : path.slice(1)) });
      }
      if (path === '/api/me') return route.fulfill({ status: signedIn ? 200 : 401, json: {
        id: 'user', displayName: '지우', today: '2026-12-16', timeZone: 'Asia/Seoul', guidePending: false,
      } });
      if (path === '/api/today') return route.fulfill({ json: { date: '2026-12-16', timeZone: 'Asia/Seoul',
        meetings: [], events: [], tasks: [], unplannedTasks: [], progress: { done: 0, total: 0 } } });
      if (path === '/api/csrf') return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: 'test' } });
      if (path === '/api/invitations/accept') {
        accepted = request.postDataJSON();
        return route.fulfill({ json: team });
      }
      if (path === '/api/teams/' + team.id) return route.fulfill({ json: { team, members: [] } });
      if (path === '/api/teams' || path === '/api/today/live-stages') return route.fulfill({ json: { items: [] } });
      return route.fulfill({ status: 404, json: {} });
    });
    const heading = name => tab.getByRole('heading', { name, exact: true }).waitFor();
    const login = () => tab.locator('.google-sign-in').click();
    await tab.goto(origin);
    await tab.locator('.google-sign-in').waitFor();
    assert.equal(await tab.locator('.app-consent[open]').count(), 0);
    await tab.locator('.google-sign-in').click({trial:true});
    await tab.getByRole('button', {name:'분석 쿠키 설정'}).click();
    await tab.getByRole('button', {name:'거절'}).click();
    assert.ok((await tab.context().cookies()).some(c => c.name === 'sr_analytics_v1' && c.value === 'no'));
    await login();
    await heading('오늘');
    await tab.goto(origin + '/?no_analytics=1');
    await heading('오늘');
    await tab.locator('.workspace-nav a[href="/teams"]').click();
    await heading('내 팀');
    await tab.reload();
    await heading('내 팀');
    await tab.locator('.team-brand').click();
    await heading('오늘');
    await tab.goto(origin + '/today');
    await heading('오늘');
    signedIn = false;
    await tab.goto(origin + '/teams');
    await login();
    await heading('내 팀');
    signedIn = false;
    await tab.goto(origin + '/invite#token=' + token);
    await heading('팀 초대');
    await login();
    await tab.getByRole('button', { name: '초대 수락' }).click();
    await tab.waitForURL(origin + '/teams/' + team.id);
    assert.deepEqual(accepted, { token });
    await tab.goto(origin + '/invite#token=short');
    await tab.getByText(/초대 코드가 없거나/).waitFor();
    await tab.getByRole('link', { name: '팀 목록으로' }).click();
    await heading('내 팀');
    await tab.close();
    console.log('PASS', width, 'home, teams, login, invite acceptance and recovery');
  }
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
