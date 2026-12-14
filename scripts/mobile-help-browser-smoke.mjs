import assert from 'node:assert/strict';
import { pathToFileURL } from 'node:url';
import { resolve } from 'node:path';

const button = (tab, name) => tab.getByRole('button', { name, exact: true });

export async function checkMobileHelp(tab, mode, output, file) {
  const guide = tab.getByRole('region', { name: '모바일 도움말' });
  const toggle = button(tab, mode + ' 이용 안내');
  await toggle.waitFor();
  assert.equal(await toggle.getAttribute('aria-expanded'), 'false');
  await toggle.click();
  await button(tab, '안내 닫고 회차 계속하기').waitFor();
  const original = tab.url();
  assert.equal(await toggle.getAttribute('aria-expanded'), 'true');
  if (mode === 'Android 웹') await guide.getByText(/설치하지 않아도/).waitFor();
  else if (mode.endsWith('Safari')) await guide.getByText(/공유 → 홈 화면에 추가/).waitFor();
  else await guide.getByText(/회차 알림을 누르면/).waitFor();
  await guide.getByText('알림과 마이크 권한 복구').click();
  await guide.getByText(/마이크 켜기/).waitFor();
  if (mode.startsWith('iPhone')) {
    await guide.getByText(/설정 → 알림/).waitFor();
    assert.equal(await guide.getByText(/Android/).count(), 0);
  }
  assert.ok(await tab.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await tab.screenshot({ path: resolve(output, file + '.png') });
  await button(tab, '안내 닫고 회차 계속하기').click();
  assert.equal(tab.url(), original);
  assert.equal(await toggle.getAttribute('aria-expanded'), 'false');
  await toggle.click();
  await guide.getByText('화면 공유와 자료 발표').click();
  await guide.getByRole('link', { name: '현재 발표로 이동' }).click();
  await tab.waitForURL(original + '#meeting-presentation');
  await tab.locator('#meeting-presentation').waitFor();
  await tab.goBack();
  await tab.waitForURL(original);
  await tab.reload();
  await toggle.waitFor();
  assert.equal(await toggle.getAttribute('aria-expanded'), 'false');
  await tab.getByRole('link', { name: '프로필 설정' }).click();
  if (await button(tab, '도움말').isVisible()) await button(tab, '도움말').click();
  await toggle.click();
  await button(tab, '안내 닫기').click();
  await tab.goBack();
  await tab.waitForURL(original);
  if (mode === 'Android 웹') {
    await toggle.click();
    for (const outcome of ['dismissed', 'error', 'accepted']) {
      await tab.evaluate(outcome => {
        window.dispatchEvent(Object.assign(new Event('beforeinstallprompt'), {
          async prompt() {
            if (outcome === 'error') throw new Error('Unavailable');
            return { outcome };
          },
        }));
      }, outcome);
      await button(guide, '앱 설치하기').press('Enter');
      const current = outcome === 'accepted' ? button(tab, 'Android 설치 앱 이용 안내') : toggle;
      await current.waitFor();
      assert.ok(await current.evaluate(el => document.activeElement === el));
      if (outcome === 'error') await guide.getByRole('alert').waitFor();
    }
  }
  console.log('PASS', file, mode, 'guide, recovery, skip, presentation, reload and settings return');
}

export async function exerciseMobileHelp({ browser, detail, oidc, output }) {
  const ipad = process.env.SHAREROOM_IPAD_WEBKIT === '1';
  const engine = ipad
    ? await (await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
      ? pathToFileURL(process.env.SHAREROOM_PLAYWRIGHT_MODULE).href : 'playwright-core')).webkit.launch()
    : browser;
  const modes = ipad ? [
    ['iPhone·iPad Safari', 'ipad-tab', false, false],
    ['iPhone·iPad 홈 화면', 'ipad-installed', true, false],
  ] : [
    ['Android 웹', 'android-web', false, false],
    ['Android 설치 앱', 'android-installed', true, false],
    ['Android 앱', 'android-twa', true, true],
    ['iPhone·iPad Safari', 'ios-tab', false, false],
    ['iPhone·iPad 홈 화면', 'ios-installed', true, false],
  ];
  try {
    for (const [mode, file, installed, app] of modes) {
      const context = await engine.newContext(ipad ? {
        viewport: installed ? { width: 1024, height: 768 } : { width: 810, height: 1080 },
        isMobile: true, hasTouch: true,
        userAgent: 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15) AppleWebKit/605.1.15 Version/18.0 Safari/605.1.15',
      } : { viewport: { width: 390, height: 844 },
        userAgent: file.startsWith('ios') ? 'Mozilla/5.0 (iPhone) Mobile Safari' : 'Mozilla/5.0 (Linux; Android 17) Chrome/158 Mobile' });
      try {
        const tab = await context.newPage();
        tab.setDefaultTimeout(10000);
        await tab.addInitScript(({ installed, app, ipad }) => {
          if (ipad) {
            Object.defineProperty(navigator, 'platform', { value: 'MacIntel' });
            Object.defineProperty(navigator, 'maxTouchPoints', { value: 5 });
          }
          if (installed) Object.defineProperty(navigator, 'standalone', { value: true });
          if (app) sessionStorage.setItem('shareroom:android', '1');
        }, { installed, app, ipad });
        if (ipad) {
          await tab.setExtraHTTPHeaders({ 'x-test-mobile-account': installed ? 'a' : 'b' });
        } else {
          await tab.route(url => url.origin === oidc.origin && url.pathname === '/authorize', route => {
            const url = new URL(route.request().url());
            url.searchParams.set('fixture_account', 'b');
            return route.continue({ url: url.href });
          });
        }
        await tab.goto(detail);
        await tab.getByRole('link', { name: 'Google로 로그인' }).click();
        await checkMobileHelp(tab, mode, output, file);
        await button(tab, '로그아웃').click();
        await tab.getByText('로그아웃했어요.').waitFor();
      } finally { await context.close(); }
    }
  } finally {
    if (ipad) await engine.close();
  }
}
