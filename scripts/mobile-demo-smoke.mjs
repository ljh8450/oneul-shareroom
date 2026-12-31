// Run from the repo root after npm run build and npm run export:demo.
// node scripts/mobile-demo-smoke.mjs <playwright-core/index.mjs> <standalone.html> <output>
import assert from 'node:assert/strict';
import { mkdirSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const standalone = pathToFileURL(resolve(process.argv[3])).href;
const out = resolve(process.argv[4]);
mkdirSync(out, { recursive: true });
const origin = 'https://oneul.test';
const dist = resolve('frontend/dist');
const decode = createRequire(resolve('frontend/package.json'))('jsqr');
const browserErrors = [];
const unexpected = [];
const results = [];
const button = (p, name) => p.getByRole('button', { name, exact: true });
const tap = (p, name) => button(p, name).click();
const capture = async (p, file) => {
  const overflow = await p.evaluate(() => Array.from(document.querySelectorAll('html, .phone, .content, dialog[open], .sheet, nav'))
    .filter(el => el.scrollWidth > el.clientWidth + 1).map(el => [el.tagName, el.className, el.scrollWidth, el.clientWidth]));
  assert.deepEqual(overflow, [], file);
  await p.screenshot({ path: resolve(out, file + '.png') });
};

async function run(browser, engine) {
  const context = await browser.newContext({ serviceWorkers: 'block', hasTouch: true, locale: 'ko-KR', timezoneId: 'America/New_York' });
  context.setDefaultTimeout(4500);
  context.on('weberror', error => browserErrors.push(error.error().message));
  let status = 401;
  let checks = 0;
  await context.route('**/*', route => {
    const req = route.request();
    const url = new URL(req.url());
    if (url.protocol === 'file:' && req.url() === standalone) return route.continue();
    if (url.origin === origin && req.method() === 'GET') {
      if (url.pathname === '/api/me' && ['/','/invite'].includes(new URL(req.frame().url()).pathname)) {
        checks++;
        return route.fulfill({ status, json: {} });
      }
      if (['/', '/invite'].includes(url.pathname)) return route.fulfill({ path: dist + '/index.html' });
      if (/^\/(assets\/[\w.-]+|icons\/[\w.-]+|demo(?:-app)?\.html|manifest\.webmanifest)$/.test(url.pathname)) {
        return route.fulfill({ path: dist + url.pathname });
      }
    }
    unexpected.push(req.method() + ' ' + req.url());
    return route.abort();
  });
  await context.addCookies([{ url: origin, name: 'sr_analytics_v1', value: 'no' }]);
  const p = await context.newPage();
  const token = 's'.repeat(40);
  await p.setViewportSize({ width: 390, height: 844 });
  await p.goto(origin + '/invite#token=' + token);
  const link = p.getByRole('link', { name: /로그인 없이 체험하기/ });
  const google = p.getByRole('link', { name: 'Google로 로그인' });
  await google.waitFor();
  assert.equal(await google.getAttribute('href'), '/oauth2/authorization/google');
  assert.equal(await link.getAttribute('href'), '/demo.html');
  const opened = context.waitForEvent('page');
  await link.click();
  const demo = await opened;
  await demo.locator('nav').waitFor();
  assert.equal(await p.evaluate(() => sessionStorage.getItem('shareroom:pending-invite')), token);
  assert.equal(await demo.evaluate(() => sessionStorage.getItem('shareroom:pending-invite')), null);
  await demo.close();
  status = 503;
  await p.goto(origin);
  await button(p, '다시 시도').waitFor();
  await link.waitFor();
  status = 401;
  await tap(p, '다시 시도');
  await google.waitFor();
  await capture(p, engine + '-login');
  await p.close();
  results.push([engine, '로그인·초대 보존·503 후 복구', '통과']);

  const before = checks;
  for (const [width, height, file] of [[320, 640, false], [390, 844, true], [768, 1024, false], [1440, 900, true], [1280, 800, false]]) {
    const tab = await context.newPage();
    const prefix = [engine, width, file ? 'file' : 'web'].join('-');
    const snap = name => capture(tab, prefix + '-' + name);
    await tab.setViewportSize({ width, height });
    if (file) await context.setOffline(true);
    const network = [];
    tab.on('request', req => {
      if (file ? req.url() !== standalone : !/^https:\/\/oneul\.test\/(demo\.html|assets\/[\w.-]+)$/.test(req.url())) network.push(req.url());
    });
    try {
      await tab.clock.install({ time: new Date('2026-12-30T01:00:00Z') });
      await tab.goto(file ? standalone : origin + '/demo.html');
      await tab.locator('nav').waitFor();
      await tab.getByText('12월 30일 수요일').waitFor();
      await tab.evaluate(() => {
        sessionStorage.setItem('shareroom:team-return', '/teams');
        localStorage.setItem('account-example', 'original');
      });
      assert.equal(await tab.locator('progress').getAttribute('value'), '1');
      await snap('today');
      if (engine === 'chromium' && width <= 390) {
        const cdp = await context.newCDPSession(tab);
        const box = await tab.locator('.week').boundingBox();
        const point = x => ({ x, y: box.y + box.height / 2 });
        // Follow a finger across the strip, decelerating before release.
        await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [point(235)] });
        for (const x of [213, 187, 146, 133, 116, 107, 106]) {
          await tab.waitForTimeout(50);
          await cdp.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [point(x)] });
        }
        await tab.waitForTimeout(50);
        await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
        await tab.getByText('1월 6일 수요일').waitFor();
        await cdp.detach();
        await button(tab, '오늘로').tap();
        await tab.getByText('12월 30일 수요일').waitFor();
      } else {
        await tap(tab, '다음 주');
        await tab.getByText('1월 6일 수요일').waitFor();
        await tap(tab, '이전 주');
      }
      if (width > 845) {
        assert.ok(await tab.locator('.brand').evaluate(el => el.naturalWidth > 0));
        if (!file) {
          await tap(tab, '휴대폰으로 열기');
          const pixels = await tab.locator('dialog > .sheet > svg').evaluate(async svg => {
            const image = new Image();
            image.src = 'data:image/svg+xml,' + encodeURIComponent(new XMLSerializer().serializeToString(svg));
            await image.decode();
            const canvas = document.createElement('canvas');
            canvas.width = canvas.height = 180;
            const ctx = canvas.getContext('2d');
            ctx.drawImage(image, 0, 0);
            return [...ctx.getImageData(0, 0, 180, 180).data];
          });
          assert.equal(decode(new Uint8ClampedArray(pixels), 180, 180)?.data, origin + '/demo.html');
          await tap(tab, '닫기');
        }
        await tab.locator('aside .step').first().click();
      } else {
        await tab.locator('.mobile-guide').tap();
        await tab.locator('dialog[open]').waitFor();
        await snap('guide');
        await tab.locator('dialog .step').first().tap();
      }
      await tab.getByLabel('제목').fill('   ');
      await tap(tab, '할 일 추가');
      await tab.getByRole('alert').waitFor();
      await tab.getByLabel('제목').fill('발표 리허설');
      await tab.getByLabel('개인 메모').fill('5분 연습하기');
      await snap('editor');
      await tap(tab, '할 일 추가');
      await tab.getByRole('checkbox', { name: '발표 리허설' }).tap();
      assert.equal(await tab.locator('progress').getAttribute('value'), '2');
      await tab.reload();
      await button(tab, '발표 리허설').waitFor();
      await tap(tab, '발표 리허설');
      assert.equal(await tab.getByLabel('개인 메모').inputValue(), '5분 연습하기');
      await tab.getByLabel('제목').fill('리허설 마무리');
      await tap(tab, '저장하기');
      await tap(tab, '리허설 마무리');
      await tap(tab, '삭제');
      await tap(tab, '취소');
      await tap(tab, '삭제');
      await tap(tab, '삭제하기');
      assert.equal(await tab.getByText('리허설 마무리').count(), 0);
      await tap(tab, '할 일 또는 약속 추가');
      await tap(tab, '개인 약속');
      await tab.getByLabel('제목').fill('운동 수업');
      await tab.getByLabel('시작 시간').fill('10:00');
      await snap('appointment');
      await tap(tab, '개인 약속 추가');
      assert.match(await tab.locator('button.event').first().innerText(), /운동 수업/);
      assert.ok(await tab.locator('button.event').first().evaluate(el =>
        el.getBoundingClientRect().bottom <= document.querySelector('nav').getBoundingClientRect().top));
      await snap('saved');
      await tab.getByRole('button', { name: /알림함/ }).click();
      await tab.locator('.notification').tap();
      await snap('team');
      await tap(tab, '내 오늘에 담기');
      await tap(tab, '팀');
      await tap(tab, '담은 준비 보기');
      assert.equal(await tab.locator('.task').filter({ hasText: '좋은 앱 화면' }).count(), 1);
      await tab.locator('.task .item').first().click();
      await tap(tab, '이 일에 집중하기');
      assert.equal(await tab.locator('select').inputValue(), 'prep');
      await tap(tab, '집중 시작');
      await tab.clock.fastForward(3500);
      await tap(tab, '일시정지');
      const paused = await tab.getByRole('timer').innerText();
      assert.match(paused, /^24:5/);
      await tab.clock.fastForward(10000);
      assert.equal(await tab.getByRole('timer').innerText(), paused);
      await tap(tab, '계속하기');
      await tab.reload();
      await tab.locator('.mini').click();
      await snap('focus');
      await tap(tab, '25분 후로 건너뛰기');
      await tab.getByText('60분', { exact: true }).waitFor();
      await tab.getByText('최근 · 좋은 앱 화면 2장 고르기').waitFor();
      await snap('record');
      await tap(tab, '집중 시작');
      await tab.clock.fastForward(1501000);
      await tab.getByText('85분', { exact: true }).waitFor();
      await tap(tab, '오늘');
      await tab.getByRole('checkbox', { name: '좋은 앱 화면 2장 고르기' }).tap();
      await tab.locator('.review').click();
      await tab.locator('textarea').fill('준비를 마쳤다.');
      await tab.getByLabel('인터뷰 질문 정리하기', { exact: true }).last().check();
      await snap('review');
      await tap(tab, '회고 저장하고 1개 넘기기');
      await tab.getByText('12월 31일 목요일').waitFor();
      assert.equal(await button(tab, '인터뷰 질문 정리하기').count(), 1);
      await tap(tab, '오늘로');
      assert.equal(await button(tab, '인터뷰 질문 정리하기').count(), 0);
      await tab.locator('.mobile-guide').click();
      await tab.getByText('모두 체험했어요!').last().waitFor();
      await tab.locator('dialog').getByText('체험 초기화').click();
      await tap(tab, '취소');
      await tab.getByText('집중 85분').waitFor();
      await tab.locator('.mobile-guide').click();
      await tab.locator('dialog').getByText('체험 초기화').click();
      await tap(tab, '초기화하기');
      await tab.reload();
      await tab.getByText('집중 35분').waitFor();
      assert.equal(await tab.locator('.task').count(), 3);
      assert.equal(await tab.getByText('운동 수업').count(), 0);
      assert.deepEqual(await tab.evaluate(() => [sessionStorage.getItem('shareroom:team-return'), localStorage.getItem('account-example')]), ['/teams', 'original']);
      assert.deepEqual(network, []);
      results.push([prefix, '추가·수정·삭제·팀·집중·회고·복원·격리·초기화', '통과']);
      console.log('PASS', prefix);
    } catch (error) {
      console.error(prefix, network, unexpected, browserErrors);
      await tab.screenshot({ path: resolve(out, 'failure-' + prefix + '.png') });
      throw error;
    } finally {
      await tab.close();
      if (file) await context.setOffline(false);
    }
  }
  const blocked = await context.newPage();
  await blocked.addInitScript(() => Object.defineProperty(window, 'sessionStorage', { get() { throw new Error('blocked'); } }));
  await blocked.goto(origin + '/demo.html');
  await blocked.locator('.warn').waitFor();
  await tap(blocked, '추가');
  await blocked.getByLabel('제목').fill('임시 할 일');
  await tap(blocked, '할 일 추가');
  await button(blocked, '임시 할 일').waitFor();
  await blocked.reload();
  await blocked.locator('.warn').waitFor();
  assert.equal(await button(blocked, '임시 할 일').count(), 0);
  results.push([engine, '저장 차단 대체 동작', '통과']);
  assert.equal(checks, before);
  await context.close();
}

for (const engine of [chromium, webkit]) {
  const browser = await engine.launch(engine === chromium ? { channel: 'chrome' } : {});
  try { await run(browser, engine.name()); }
  finally { await browser.close(); }
}
assert.deepEqual(unexpected, []);
assert.deepEqual(browserErrors, []);
writeFileSync(resolve(out, 'results.json'), JSON.stringify({ results, unexpected, browserErrors }, null, 2));
console.log('PASS', results.length, 'scenarios');
