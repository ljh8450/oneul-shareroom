import assert from 'node:assert/strict';
import { resolve } from 'node:path';

const button = (tab, name) => tab.getByRole('button', { name, exact: true });

export async function checkMobileHelp(tab, mode, output, file) {
  const guide = tab.getByRole('region', { name: '모바일 도움말' });
  const toggle = button(tab, mode + ' 이용 안내');
  await button(tab, '안내 닫고 회차 계속하기').waitFor();
  const original = tab.url();
  assert.equal(await toggle.getAttribute('aria-expanded'), 'true');
  if (mode === 'Android 웹') await guide.getByText(/설치하지 않아도/).waitFor();
  else if (mode.endsWith('Safari')) await guide.getByText(/공유 → 홈 화면에 추가/).waitFor();
  else await guide.getByText(/회차 알림을 누르면/).waitFor();
  await guide.getByText('알림과 마이크 권한 복구').click();
  await guide.getByText(/마이크 켜기/).waitFor();
  await tab.screenshot({ path: resolve(output, file + '.png') });
  await button(tab, '안내 닫고 회차 계속하기').click();
  assert.equal(tab.url(), original);
  assert.equal(await toggle.getAttribute('aria-expanded'), 'false');
  await toggle.click();
  await guide.getByText('화면 공유와 자료 발표').click();
  await guide.getByRole('link', { name: '현재 발표로 이동' }).click();
  await tab.waitForURL(original + '#meeting-presentation');
  await tab.goBack();
  await tab.waitForURL(original);
  await tab.reload();
  await toggle.waitFor();
  assert.equal(await toggle.getAttribute('aria-expanded'), 'false');
  await tab.getByRole('link', { name: '프로필 설정' }).click();
  await toggle.click();
  await button(tab, '안내 닫기').click();
  await tab.goBack();
  await tab.waitForURL(original);
  console.log('PASS', file, mode, 'guide, recovery, skip, presentation, reload and settings return');
}

export async function exerciseMobileHelp({ browser, detail, oidc, output }) {
  for (const [mode, file, installed, app] of [
    ['Android 웹', 'android-web', false, false],
    ['Android 설치 앱', 'android-installed', true, false],
    ['Android 앱', 'android-twa', true, true],
    ['iPhone·iPad Safari', 'ios-tab', false, false],
    ['iPhone·iPad 홈 화면', 'ios-installed', true, false],
  ]) {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 },
      userAgent: file.startsWith('ios') ? 'Mozilla/5.0 (iPhone) Mobile Safari' : 'Mozilla/5.0 (Linux; Android 17) Chrome/158 Mobile' });
    try {
      const tab = await context.newPage();
      tab.setDefaultTimeout(10000);
      await tab.addInitScript(({ installed, app }) => {
        if (installed) Object.defineProperty(navigator, 'standalone', { value: true });
        if (app) sessionStorage.setItem('shareroom:android', '1');
      }, { installed, app });
      await tab.route(url => url.origin === oidc.origin && url.pathname === '/authorize', route => {
        const url = new URL(route.request().url());
        url.searchParams.set('fixture_account', 'b');
        return route.continue({ url: url.href });
      });
      await tab.goto(detail);
      await tab.getByRole('link', { name: 'Google로 로그인' }).click();
      await checkMobileHelp(tab, mode, output, file);
      await button(tab, '로그아웃').click();
      await tab.getByText('로그아웃했어요.').waitFor();
    } finally { await context.close(); }
  }
}
