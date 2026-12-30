// Node 24 and a built frontend. Exercise the first /teams visit without network access.
import assert from 'node:assert/strict';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(resolve(process.argv[2] || process.env.SHAREROOM_PLAYWRIGHT_MODULE)));
const browser = await chromium.launch({ channel: 'chrome' });
const root = resolve('frontend/dist');
const origin = 'https://entry.invalid';
const account = { id: '11111111-1111-4111-8111-111111111111', displayName: '지우', today: '2026-12-31', timeZone: 'Asia/Seoul' };
const team = { id: '22222222-2222-4222-8222-222222222222', name: '저녁 독서회', role: 'LEADER' };
try {
  for (const mode of ['joined', 'previous', '503', '401', '403', 'mismatch', 'invalid', 'chunk']) {
    const page = await browser.newPage({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block' });
    page.setDefaultTimeout(7000);
    await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
    const calls = [], errors = [];
    let repaired = false;
    page.on('pageerror', error => errors.push(error.message));
    await page.route('**/*', route => {
      const request = route.request(), { origin: host, pathname } = new URL(request.url());
      assert.equal(host, origin);
      assert.equal(request.method(), 'GET');
      if (!pathname.startsWith('/api/')) {
        if (mode === 'chunk' && !repaired && pathname.startsWith('/assets/TeamWorkspace-') && pathname.endsWith('.js'))
          return route.abort();
        const path = resolve(root, pathname === '/teams' ? 'index.html' : pathname.slice(1));
        assert.ok(path.startsWith(root + sep));
        return route.fulfill({path});
      }
      if (pathname === '/api/me') {
        const combined = request.headers()['x-include-teams'] === '1';
        calls.push(combined ? 'combined' : 'account');
        if (!combined || mode === 'previous') return route.fulfill({json:account});
        if (!repaired && ['401','403','503'].includes(mode)) return route.fulfill({status:Number(mode), json:{}});
        return route.fulfill({json:{account,
          viewer:!repaired && mode === 'mismatch' ? 'someone-else' : account.id,
          items:[!repaired && mode === 'invalid' ? {...team, role:null} : team]}});
      }
      if (pathname === '/api/teams') {
        calls.push('teams');
        return route.fulfill({json:{items:[team]}});
      }
      if (pathname === '/api/inbox/unread-count')
        return route.fulfill({json:{viewer:account.id, notices:0, interactions:0}});
      return route.fulfill({status:404, json:{}});
    });
    await page.goto(origin + '/teams');
    const blocked = ['403','invalid','mismatch','chunk'].includes(mode);
    if (blocked || mode === '401') {
      if (mode === '401') await page.locator('.google-sign-in').waitFor();
      else await page.getByRole('alert').waitFor();
      assert.equal(await page.locator('.team-row-link').count(), 0);
      assert.deepEqual(calls, ['combined']);
      if (blocked) {
        repaired = true;
        await page.getByRole('button', {name: mode === 'chunk' ? '새로고침' : '다시 시도', exact:true}).click();
      }
    }
    if (mode !== '401') {
      await page.getByText(team.name, {exact:true}).waitFor();
      const expected = mode === '503' ? ['combined','account','teams'] :
        mode === 'previous' ? ['combined','teams'] : !blocked ? ['combined'] :
        mode === 'chunk' ? ['combined','combined'] : ['combined','account','teams'];
      assert.deepEqual(calls, expected);
    }
    assert.deepEqual(errors, []);
    console.log('PASS', mode, calls);
    await page.close();
  }
} finally {
  await browser.close();
}
