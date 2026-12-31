// Node 24 from the repository root. Arguments match demo-social-smoke, plus demo.html, demo-app.html or file.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [playwright, output, build = 'frontend/dist', engineFilter, widthFilter, entry = 'demo.html'] = process.argv.slice(2);
const { chromium, webkit } = await import(pathToFileURL(resolve(playwright)));
const dist = resolve(build);
const origin = 'https://preview.test';
const file = entry === 'file';
const source = file ? 'demo.html' : entry;
const start = file ? pathToFileURL(resolve(dist, source)).href : origin + '/' + source;
const out = resolve(output);
mkdirSync(out, { recursive: true });
const sizes = [[320,640], [390,844], [768,1024], [1366,900]];
const modes = { empty: '데이터 없음', normal: '보통', many: '많음' };
const btn = (root, name) => root.getByRole('button', { name, exact: typeof name === 'string' });
const click = (root, name) => btn(root, name).click();
const rows = [];

async function run(browser, engine, width, height, mode) {
  const name = [engine, width, mode].join('-');
  const row = { name, version: browser.version(), width, height, mode, passed: false, requests: [], errors: [], screens: {} };
  const ctx = await browser.newContext({ viewport: { width, height }, locale: 'ko-KR', timezoneId: 'Asia/Seoul',
    hasTouch: width <= 768, isMobile: width <= 768, serviceWorkers: 'block' });
  ctx.setDefaultTimeout(6000);
  await ctx.setOffline(true);
  await ctx.route('**/*', route => {
    const url = new URL(route.request().url());
    row.requests.push(url.pathname);
    if (file && url.href.split('#')[0] === start) return route.continue();
    if (!file && route.request().method() === 'GET' && url.origin === origin &&
        (/^\/demo(-app)?\.html$/.test(url.pathname) || (entry === 'demo-app.html' && /^\/assets\/[\w-]+\.js$/.test(url.pathname)))) {
      return route.fulfill({ path: resolve(dist, url.pathname.slice(1)) });
    }
    row.errors.push(url.href);
    return route.abort();
  });
  await ctx.routeWebSocket('**/*', socket => { row.errors.push(socket.url()); socket.close(); });
  const page = await ctx.newPage();
  page.on('pageerror', error => row.errors.push(error.message));
  const panel = page.locator('dialog[open]');
  const nav = name => click(page.locator('nav'), name);
  const planner = page.locator('.planner');
  const date = planner.getByLabel('일정 날짜 선택');
  const edit = label => click(planner, label);
  const preset = label => click(page.locator('.examples'), label);
  const check = title => planner.getByRole('checkbox', { name: title, exact: true });
  const counts = async () => [await planner.getByRole('checkbox').count(), await planner.locator('button.event').count()];
  const numbers = () => planner.locator('.picker .facts strong').allInnerTexts();
  const visibleDate = async () => {
    await planner.locator('.selected').waitFor();
    await page.waitForFunction(() => {
      const node = document.querySelector('.selected');
      const rect = node.getBoundingClientRect(), frame = node.closest('.content').getBoundingClientRect();
      return rect.top >= frame.top - 1 && rect.bottom <= frame.bottom + 1;
    });
  };
  const choose = async value => {
    await date.fill(value);
    await date.blur();
    assert.equal(await date.inputValue(), value);
  };
  async function snap(view) {
    await page.locator('.content').evaluate(async node => {
      node.scrollTop = 0;
      await document.fonts.ready;
      await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)));
    });
    const info = await page.evaluate(() => {
      const area = document.querySelector('.content');
      const overflow = [...document.querySelectorAll('body,.phone,.content,.planner,.dates,.range,.facts,.planner .block,nav,dialog[open]')]
        .filter(node => node.scrollWidth > node.clientWidth + 1).map(node => node.className || node.nodeName);
      return { overflow, height: area.clientHeight, scroll: area.scrollHeight, selected: document.querySelector('.examples [aria-pressed=true]').innerText,
        tabs: [...document.querySelectorAll('nav button')].map(node => {
          const { width, height } = node.getBoundingClientRect();
          return [node.getAttribute('aria-label'), width, height];
        }) };
    });
    row.screens[view] = info;
    await page.screenshot({ path: resolve(out, name + '-' + view + '.png'), animations: 'disabled' });
    assert.deepEqual(info.overflow, []);
    assert.equal(info.selected, modes[mode]);
    assert.equal(info.tabs.length, 7);
    assert(info.tabs.every(([, w, h]) => w >= 44 && h >= 44), JSON.stringify(info.tabs));
  }

  try {
    await page.goto(start + '#planner');
    await date.waitFor();
    assert.equal(page.url(), (file ? start : origin + '/demo.html') + '#planner');
    if (entry === 'demo-app.html') {
      assert.equal(row.requests.filter(path => path.endsWith('.js')).length, 1);
      assert(!row.requests.includes('/demo.html'), 'unexpected fallback during startup');
    }
    assert.equal(await page.locator('nav [aria-current]').getAttribute('aria-label'), '일정');
    assert.equal(await page.locator('.examples [aria-pressed=true]').innerText(), '보통');
    if (!file && width > 900 && mode === 'normal') {
      await click(page.locator('aside'), '휴대폰으로 열기');
      await panel.locator('svg[width="180"]').waitFor();
      await click(panel, '닫기');
    }
    const today = await date.inputValue();
    const tomorrow = new Date(Date.parse(today) + 86400000).toISOString().slice(0, 10);
    if (mode !== 'normal') await preset(modes[mode]);
    const expected = { empty: [0,0], normal: [3,2], many: [8,4] }[mode];
    assert.deepEqual(await counts(), expected);
    await snap('week');
    await edit('하루');
    const stats = await numbers();
    assert.deepEqual(stats.slice(0, 2), { empty: ['0/0','0건'], normal: ['1/3','2건'], many: ['5/8','4건'] }[mode]);
    await snap('day');
    await edit('다음 날짜');
    assert.equal(await date.inputValue(), tomorrow);
    await edit('회고');
    await planner.getByText('회고는 오늘까지의 날짜에 쓸 수 있어요.').waitFor();
    await edit('일정표');
    await edit('이전 날짜');
    await edit('월간');
    await snap('month');
    await planner.locator('.dates [aria-current]').click();
    await visibleDate();
    await edit('통계');
    await snap('stats');
    await edit('회고');
    await snap('review');
    await edit(/달력 펼치기/);
    await planner.locator('.dates [aria-current]').click();
    await edit('일정표');
    await edit('주간');
    await edit('다음 주');
    await edit('이전 주');
    assert.equal(await date.inputValue(), today);

    if (mode === 'normal') {
      await edit('할 일 추가');
      await panel.getByLabel('제목').fill('   ');
      await click(panel, '할 일 추가');
      await panel.getByRole('alert').waitFor();
      await panel.getByLabel('제목').fill('모바일 일정 테스트');
      await panel.getByLabel('개인 메모').fill('첫 화면에서 찾기');
      await click(panel, '할 일 추가');
      await check('모바일 일정 테스트').click();
      await edit('하루');
      assert.equal((await numbers())[0], '2/4');
      await nav('오늘');
      assert.equal(await page.getByRole('checkbox', { name: '모바일 일정 테스트' }).getAttribute('aria-checked'), 'true');
      await nav('일정');
      await page.goBack();
      await page.locator('.week').waitFor();
      await page.goForward();
      await planner.waitFor();
      await preset('데이터 없음');
      assert.equal(await check('모바일 일정 테스트').count(), 0);
      await preset('많음');
      assert.equal(await check('모바일 일정 테스트').count(), 0);
      await preset('보통');
      assert.equal(await check('모바일 일정 테스트').getAttribute('aria-checked'), 'true');
      await edit('모바일 일정 테스트');
      assert.equal(await panel.getByLabel('개인 메모').inputValue(), '첫 화면에서 찾기');
      await panel.getByLabel('제목').fill('수정한 테스트');
      await click(panel, '저장하기');
      await edit('회고');
      await edit(/회고 쓰기/);
      await panel.getByRole('textbox').fill('휴대폰에서 일정을 정리했다.');
      await panel.getByRole('checkbox').first().check();
      await click(panel, /회고 저장하고 1개 넘기기/);
      assert.equal(await date.inputValue(), tomorrow);
      await edit('오늘');
      await edit('회고');
      await edit(/회고 편집/);
      assert.equal(await panel.getByRole('textbox').inputValue(), '휴대폰에서 일정을 정리했다.');
      await panel.getByRole('textbox').fill('다시 확인했다.');
      await click(panel, '회고 저장하기');
      await planner.getByText('다시 확인했다.').waitFor();
      await page.reload();
      await check('수정한 테스트').waitFor();
      assert.equal(await check('수정한 테스트').getAttribute('aria-checked'), 'true');
      await edit('수정한 테스트');
      await click(panel, '삭제');
      await click(panel, '취소');
      await click(panel, '삭제');
      await click(panel, '삭제하기');
      await check('수정한 테스트').waitFor({ state: 'detached' });
      await preset('현재 예시 초기화');
      await click(panel, '초기화하기');
      assert.deepEqual(await counts(), [3,2]);
      await edit('회고');
      await btn(planner, /회고 쓰기/).waitFor();
    } else if (mode === 'empty') {
      await edit('개인 약속 추가');
      await panel.getByLabel('제목').fill('작은 모임');
      await panel.getByLabel('시작 시간').fill('08:30');
      await click(panel, '개인 약속 추가');
      await edit(/08:30 작은 모임/);
      await panel.getByLabel('시작 시간').fill('13:15');
      await click(panel, '저장하기');
      await planner.getByText('13:15').waitFor();
      await nav('할 일 또는 약속 추가');
      await panel.getByLabel('제목').fill('장소 알아보기');
      await click(panel, '할 일 추가');
      await check('장소 알아보기').waitFor();
      await preset('보통');
      assert.deepEqual(await counts(), [3,2]);
      await check('인터뷰 질문 정리하기').click();
      await preset('많음');
      assert.deepEqual(await counts(), [8,4]);
      await page.reload();
      await preset('데이터 없음');
      await planner.getByText('13:15').waitFor();
      assert.deepEqual(await counts(), [1,1]);
      await preset('현재 예시 초기화');
      await click(panel, '취소');
      assert.deepEqual(await counts(), [1,1]);
      await preset('현재 예시 초기화');
      await click(panel, '초기화하기');
      assert.deepEqual(await counts(), [0,0]);
      await preset('보통');
      assert.deepEqual(await counts(), [3,2]);
      assert.equal(await check('인터뷰 질문 정리하기').getAttribute('aria-checked'), 'true');
    } else {
      await edit('월간');
      await choose('2028-01-31');
      await edit('다음 달');
      assert.equal(await date.inputValue(), '2028-02-29');
      assert.equal(await planner.locator('.dates button').count(), 29);
      await choose('0001-01-01');
      assert(await btn(planner, '이전 달').isDisabled());
      await choose('9999-12-31');
      assert(await btn(planner, '다음 달').isDisabled());
      await edit('오늘');
      await edit('통계');
      await planner.locator('.report .item').last().click();
      await date.waitFor();
      await visibleDate();
      if (await date.inputValue() !== today) await edit('오늘');
      await edit('하루');
      const first = planner.getByRole('checkbox').first();
      const title = await first.getAttribute('aria-label');
      await first.click();
      assert.equal((await numbers())[0], '6/8');
      await preset('데이터 없음');
      await preset('많음');
      assert.equal(await check(title).getAttribute('aria-checked'), 'true');
      await page.evaluate(() => {
        const key = 'oneul.mobile-demo.v1';
        const data = JSON.parse(sessionStorage.getItem(key));
        data.plans['데이터 없음'] = { items: [null] };
        sessionStorage.setItem(key, JSON.stringify(data));
      });
      await page.reload();
      await preset('많음');
      assert.equal(await check(title).getAttribute('aria-checked'), 'true');
      await preset('데이터 없음');
      assert.deepEqual(await counts(), [0,0]);
      if (width <= 900) await page.locator('.mobile-guide').click();
      await click(width <= 900 ? panel : page.locator('aside'), '체험 초기화');
      await click(panel, '초기화하기');
      await nav('일정');
      assert.deepEqual(await counts(), [3,2]);
      await preset('많음');
      assert.equal(await check(title).getAttribute('aria-checked'), 'false');
      await page.addInitScript(() => {
        Object.defineProperty(window, 'sessionStorage', { get() { throw new Error('storage disabled'); } });
      });
      await page.reload();
      await page.locator('.warn').waitFor();
      await preset('많음');
      await planner.getByRole('checkbox').first().click();
      await edit('하루');
      assert.equal((await numbers())[0], '6/8');
    }
    assert.deepEqual(row.errors, []);
    assert.equal(await page.evaluate(() => localStorage.length), 0);
    row.passed = true;
  } catch (error) {
    row.failure = error.message.slice(0, 650);
    row.debug = (await page.locator('body').innerText().catch(() => '')).slice(-550);
    await page.screenshot({ path: resolve(out, name + '-failure.png') }).catch(() => {});
  } finally {
    await ctx.close();
  }
  console.log(name, row.passed ? 'PASS' : row.failure);
  writeFileSync(resolve(out, name + '.json'), JSON.stringify(row, null, 2) + '\n');
  return row;
}

for (const [engine, type] of Object.entries({ chrome: chromium, webkit })) {
  if (engineFilter && engineFilter !== 'all' && engineFilter !== engine) continue;
  const browser = await type.launch(engine === 'chrome' ? { channel: 'chrome', args: ['--disable-background-networking', '--disable-sync'] } : {});
  try {
    for (const [w, h] of sizes) {
      if (widthFilter && widthFilter !== 'all' && Number(widthFilter) !== w) continue;
      rows.push(...await Promise.all(Object.keys(modes).map(mode => run(browser, engine, w, h, mode))));
    }
  } finally {
    await browser.close();
  }
}
assert(rows.length);
const summary = { entry, hash: createHash('sha256').update(readFileSync(resolve(dist, source))).digest('hex'),
  passed: rows.filter(r => r.passed).length, total: rows.length, rows };
writeFileSync(resolve(out, 'results.json'), JSON.stringify(summary, null, 2) + '\n');
if (summary.passed !== summary.total) process.exitCode = 1;
