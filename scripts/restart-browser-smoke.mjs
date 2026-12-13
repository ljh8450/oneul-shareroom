import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

export async function exerciseRestart({ chromium, address, oidc, output }) {
  for (const mobile of [false, true]) {
    const dir = await mkdtemp(join(tmpdir(), 'oneul-restart-'));
    let context;
    try {
      for (const step of ['login', 'return', 'logout-check']) {
        context = await chromium.launchPersistentContext(dir, {
          ...(process.env.SHAREROOM_CHROME_PATH ? { executablePath: process.env.SHAREROOM_CHROME_PATH } : { channel: 'chrome' }),
          viewport: mobile ? { width: 390, height: 844 } : { width: 1280, height: 800 },
          ...(mobile ? { userAgent: 'Mozilla/5.0 (Linux; Android 17) Chrome/158 Mobile', hasTouch: true } : {}),
        });
        const tab = context.pages()[0];
        tab.setDefaultTimeout(12000);
        if (mobile) await tab.addInitScript(() => Object.defineProperty(navigator, 'standalone', { value: true }));
        const login = tab.getByRole('link', { name: 'Google로 로그인' });
        const logout = tab.getByRole('button', { name: '로그아웃', exact: true });
        await tab.goto(address + '/today');
        if (step === 'login') {
          await tab.route(url => url.origin === oidc.origin && url.pathname === '/authorize', route => {
            const url = new URL(route.request().url());
            url.searchParams.set('fixture_account', 'repeat-d');
            return route.continue({ url: url.href });
          });
          await login.click();
          await logout.waitFor();
          const session = (await context.cookies(address)).find(cookie => cookie.name === 'SESSION');
          assert.ok(session?.httpOnly && session.expires > Date.now() / 1000 + 29 * 86400);
        } else if (step === 'return') {
          await logout.waitFor();
          await tab.getByRole('heading', { name: '오늘', exact: true }).waitFor();
          await tab.screenshot({ path: join(output, mobile ? 'pwa-return.png' : 'web-return.png') });
          if (!mobile) {
            await context.setOffline(true);
            await logout.click();
            await tab.getByText(/로그아웃 완료를 확인하지 못했어요/).waitFor();
            await context.setOffline(false);
            await tab.getByRole('button', { name: '다시 시도' }).click();
            await tab.getByText(/로그아웃을 완료하지 못했어요/).waitFor();
          }
          await logout.click();
          await tab.getByText('로그아웃했어요.').waitFor();
        } else {
          await login.waitFor();
          await tab.getByText(/최대 30일 동안/).waitFor();
        }
        await context.close();
        context = null;
      }
      console.log('PASS process restart, logout and second restart', mobile ? 'installed mobile emulation' : 'desktop');
    } finally {
      await context?.close();
      await rm(dir, { recursive: true, force: true, maxRetries: 3 });
    }
  }
}
