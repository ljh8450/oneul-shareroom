// node scripts/routine-draft-smoke.mjs <playwright-core/index.mjs> <output> [dist] [--before] [--webkit]
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
const dist = resolve(process.argv.slice(4).find(arg => !arg.startsWith('--')) ?? 'frontend/dist');
const before = process.argv.includes('--before');
const origin = 'https://routine.invalid', date = '2026-12-25';
mkdirSync(out, { recursive: true });
const apple = process.argv.includes('--webkit');
const browser = apple ? await webkit.launch() : await chromium.launch({ channel: 'chrome' });
try {
  for (const width of [360, 1366]) {
    const mobile = width < 640;
    const page = await browser.newPage({ viewport: { width, height: mobile ? 800 : 900 }, hasTouch: mobile,
      userAgent: mobile && apple ? 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1' : undefined,
      isMobile: mobile, serviceWorkers: 'block', locale: 'ko-KR', timezoneId: 'Asia/Seoul' });
    page.setDefaultTimeout(12000);
    const writes = [], templates = [], errors = [];
    const hold = Promise.withResolvers();
    page.on('pageerror', error => errors.push(error.message));
    await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
    await page.route('**/*', async route => {
      const req = route.request();
      const { origin: host, pathname: path } = new URL(req.url());
      if (host !== origin) return route.abort();
      if (!path.startsWith('/api/')) {
        const file = resolve(dist, /^\/(assets|icons)\//.test(path) ? path.slice(1) : 'index.html');
        assert.ok(file.startsWith(dist + sep));
        return route.fulfill({ path: file });
      }
      const json = (json, status = 200) => route.fulfill({ status, json });
      if (path === '/api/me') return json({ id: 'qa', displayName: '소연', today: date, timeZone: 'Asia/Seoul' });
      if (path === '/api/csrf') return json({ token: 'qa', headerName: 'X-CSRF-TOKEN', viewer: 'qa' });
      if (path === '/api/today') return json({ date, events: [], meetings: [], tasks: [], unplannedTasks: [],
        progress: { total: 0, done: 0 } });
      if (path.endsWith('/routine')) return json({ date, entries: [], templateId: null, templates });
      if (path === '/api/planner/routine-templates' && req.method() === 'POST') {
        const body = req.postDataJSON();
        writes.push({ key: req.headers()['idempotency-key'], body });
        if (writes.length === 1) {
          await hold.promise;
          return json({}, 503);
        }
        templates.push({ ...body, id: 't' + templates.length, isDefault: false, version: 1 });
        return json(templates.at(-1), 201);
      }
      if (path.endsWith('/candidates')) return json({ reflection: null, candidates: [] });
      if (path.includes('/weeks/')) return json({ days: [] });
      if (path.startsWith('/api/ai/')) return json([]);
      return json({ items: [] });
    });

    await page.goto(origin + '/today');
    if (mobile && !before) await page.locator('.today-tools summary').click();
    if (mobile) await page.locator('button[data-view="루틴"]').click();
    const panel = page.getByRole('region', { name: '반복 루틴' });
    const button = name => panel.getByRole('button', { name, exact: true });
    const editor = panel.getByRole('form', { name: '루틴 만들기' });
    const name = editor.getByLabel('루틴 이름');
    const item = editor.getByLabel('항목 이름');
    const choices = panel.locator('#routine-today, #routine-default');
    await button('루틴 만들기').waitFor();
    const emptyChoices = await choices.count();
    await panel.screenshot({ path: resolve(out, width + '-empty.png') });
    await button('루틴 만들기').click();
    await name.fill('읽기 습관');
    await item.fill('책 한 장');
    await editor.getByLabel('기본 분량').fill('10쪽');
    await editor.getByLabel('반복', { exact: true }).selectOption('WEEKDAYS');
    await editor.getByLabel('시작 시각 (서울)').fill('09:30');
    await editor.getByLabel('시작할 때 알림').check();
    const post = page.waitForRequest(req => req.method() === 'POST' && req.url().endsWith('/routine-templates'));
    await button('루틴 저장').click();
    await post;
    const locked = await editor.locator('input:enabled, select:enabled, button:enabled').count() === 0;
    hold.resolve();
    await panel.getByRole('alert').waitFor();
    assert.equal(await item.inputValue(), '책 한 장');
    assert.ok(await name.isEditable());

    // A sample can be added while the failed draft is open or folded.
    if (!mobile) await button('작성 닫기').click();
    await button('예시 루틴 추가').click();
    await panel.getByText(/기본 생활 루틴.*저장했어요/).waitFor();
    await panel.locator('#routine-default option[value="t0"]').waitFor({ state: 'attached' });
    const open = await editor.isVisible();
    if (!open) await button('루틴 만들기').click();
    const preserved = await name.inputValue() === '읽기 습관' && await item.inputValue() === '책 한 장';
    await name.evaluate(input => input.scrollIntoView({ block: 'center' }));
    await page.screenshot({ path: resolve(out, width + '-draft.png') });
    console.log({ width, emptyChoices, locked, open, preserved });
    if (!before) {
      assert.equal(emptyChoices, 0);
      assert.equal(await choices.count(), 2);
      assert.ok(locked && preserved);
      assert.equal(open, mobile);
      await button('루틴 저장').click();
      await editor.waitFor({ state: 'hidden' });
      await panel.locator('#routine-today option[value="t1"]').waitFor({ state: 'attached' });
      assert.equal(writes.length, 3);
      assert.ok(writes[0].key && writes[0].key !== writes[1].key);
      assert.deepEqual(writes[2], writes[0]);
      assert.deepEqual(templates.map(template => template.title), ['기본 생활 루틴', '읽기 습관']);
      await button('루틴 만들기').click();
      assert.equal(await name.inputValue(), '');
      assert.equal(await item.inputValue(), '');
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
      console.log('PASS empty settings, draft lock, 503, example, retry key and body, successful reset', width);
    }
    assert.deepEqual(errors, []);
    await page.close();
  }
} finally {
  await browser.close();
}
