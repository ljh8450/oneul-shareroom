// Node 24. Run from the project root. No real accounts, remote APIs or external assets.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [playwright, output, build = 'frontend/dist', engineFilter, widthFilter] = process.argv.slice(2);
const { chromium, webkit } = await import(pathToFileURL(resolve(playwright)));
const dist = resolve(build);
const origin = 'https://preview.test';
const viewport = [[320,640],[390,844],[768,1024],[1366,900]];
const states = { empty: '데이터 없음', normal: '보통', many: '많음' };
const tabs = { teams: '팀', friends: '친구', inbox: '알림함' };
const out = resolve(output);
mkdirSync(out, { recursive: true });
const btn = (root, name) => root.getByRole('button', { name, exact: typeof name === 'string' });
const click = (root, name) => btn(root, name).click();
const rows = [];

async function run(browser, engine, width, height, mode) {
  const name = [engine,width,mode].join('-');
  const row = { name, version: browser.version(), width, height, mode, passed: false, unexpected: [], errors: [], screens: {} };
  const ctx = await browser.newContext({ viewport: { width,height }, locale: 'ko-KR', timezoneId: 'Asia/Seoul',
    hasTouch: width <= 768, isMobile: width <= 768, serviceWorkers: 'block' });
  ctx.setDefaultTimeout(12000);
  await ctx.setOffline(true);
  await ctx.route('**/*', route => {
    const url = new URL(route.request().url());
    if (route.request().method() === 'GET' && url.origin === origin && /^\/(demo\.html|assets\/[\w-]+\.(css|js))$/.test(url.pathname)) {
      return route.fulfill({ path: resolve(dist,url.pathname.slice(1)) });
    }
    row.unexpected.push(url.href);
    return route.abort();
  });
  await ctx.routeWebSocket('**/*', socket => { row.unexpected.push(socket.url()); socket.close(); });
  const p = await ctx.newPage();
  p.on('pageerror', error => row.errors.push(error.message));
  const dialog = p.locator('dialog[open]');
  const nav = page => click(p.locator('nav'), page === '알림함' ? /알림함/ : page);
  const preset = label => click(p.locator('.examples'), label);
  const search = name => p.getByRole('searchbox', { name });
  async function snap(page) {
    await p.evaluate(async () => { await document.fonts.ready; await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))); });
    const info = await p.evaluate(() => {
      const visible = selector => [...document.querySelectorAll(selector)].filter(el => el.offsetWidth && el.offsetHeight);
      const overflow = visible('html,.phone,.content,nav,.examples,.block,.contacts,.contact,.alert-row,.team-tabs,.sheet,.directory-search')
        .filter(el => el.scrollWidth - el.clientWidth > 1).map(el => el.className);
      const frame = document.querySelector('.content');
      return { overflow, height: frame.scrollHeight, area: frame.clientHeight, count: visible('.entries > *, .alert-row').length,
        selected: document.querySelector('.examples [aria-pressed=true]').innerText,
        current: document.querySelector('nav [aria-current]').innerText };
    });
    row.screens[page] = info;
    await p.screenshot({ path: resolve(out,name+'-'+page+'.png'), animations: 'disabled' });
    assert.deepEqual(info.overflow, []);
    if (page in tabs) {
      assert.equal(new URL(p.url()).hash, '#'+page);
      assert.equal(info.selected, states[mode]);
      assert(info.current.includes(tabs[page]));
    }
  }
  try {
    await p.goto(origin + '/demo.html#teams');
    await btn(p,'팀 만들기').waitFor();
    assert.equal(await p.locator('.examples [aria-pressed=true]').innerText(),'보통');
    if (mode !== 'normal') await preset(states[mode]);
    await snap('teams');
    await nav('친구');
    await snap('friends');
    await nav('알림함');
    await snap('inbox');
    const counts = Object.values(row.screens).map(s => s.count);
    assert.deepEqual(counts, mode === 'empty' ? [0,0,0] : mode === 'many' ? [8,8,8] : [4,5,6]);
    if (mode === 'empty') {
      await click(p,'팀 보기');
      await click(p,'팀 만들기');
      await dialog.getByLabel('팀 이름').fill('   ');
      await click(dialog,'팀 생성');
      await dialog.getByRole('alert').waitFor();
      await dialog.getByLabel('팀 이름').fill('토요일 독서 모임');
      await click(dialog,'팀 생성');
      await click(p,'첫 회차 만들기');
      await dialog.getByLabel('모임 이름').fill('동화 이야기');
      await click(dialog,'회차 만들기');
      await p.getByText('동화 이야기').waitFor();
      await click(p,'초대');
      await click(p,'친구 보기');
      await click(p,'친구 추가');
      await dialog.getByLabel('친구 이름').fill('다온');
      await click(dialog,'친구 요청 보내기');
      await nav('팀');
      await click(p,'다온 님 초대');
      await nav('알림함');
      await click(p,/다온 님이 팀 초대를 수락했어요/);
      await p.getByText('다온',{exact:true}).waitFor();
      await preset('보통');
      await preset('데이터 없음');
      await p.getByText('토요일 독서 모임').waitFor();
      await click(p,'현재 예시 초기화');
      await click(dialog,'취소');
      await p.getByText('토요일 독서 모임').waitFor();
      await click(p,'현재 예시 초기화');
      await click(dialog,'초기화하기');
      await p.getByText('아직 참여한 팀이 없어요').waitFor();
      await nav('친구');
      assert.equal(await p.locator('.contact').count(),0);
      await nav('알림함');
      assert.equal(await p.locator('.alert-row').count(),0);
    } else if (mode === 'many') {
      await p.getByLabel('알림 페이지', {exact:true}).selectOption('1');
      await click(p,'다음 알림 페이지');
      assert.equal(await p.getByLabel('알림 페이지',{exact:true}).inputValue(),'2');
      await click(p,'이전 알림 페이지');
      await p.getByLabel('알림 종류').selectOption({label:'회의록'});
      await click(p,'안 읽음');
      assert.equal(await p.locator('.alert-row').count(),2);
      await p.locator('.alert-row').first().click();
      await p.getByText('지난 회의록').waitFor();
      await p.goBack();
      await p.locator('.demo-inbox').waitFor();
      assert.equal(await p.locator('.alert-row').count(),1);
      await click(p,'모두 읽음');
      await click(p,'전체 알림 보기');
      await click(p,'읽음');
      assert.equal(await p.locator('.alert-row').count(),8);
      await nav('팀');
      await click(p,'내 팀');
      await click(p,'다음 팀 페이지');
      await search('팀 이름 검색').fill('없는 팀 이름');
      await click(p,'검색 지우기');
      await search('팀 이름 검색').fill('서해 사진');
      await click(p,/서해 사진 여행/);
      await click(p,'내 팀');
      assert.equal(await search('팀 이름 검색').inputValue(),'서해 사진');
      await search('팀 이름 검색').fill('모바일');
      await click(p,'모바일 디자인 스터디 팀장');
      await click(p,'멤버');
      await click(p,'다음 멤버 페이지');
      await search('멤버 이름 검색').fill('은별');
      await p.getByText('은별',{exact:true}).waitFor();
      await nav('친구');
      await click(p,'다음 친구 페이지');
      await click(p,'이전 친구 페이지');
      await click(p,/친구 요청 받은/);
      await click(p.getByRole('group',{name:'서윤 친구 요청'}),'거절');
      assert.equal(await p.getByRole('group',{name:'서윤 친구 요청'}).count(),0);
    } else {
      await p.locator('.notification').click();
      await click(p,'내 오늘에 담기');
      await p.getByRole('checkbox', {name:'좋은 앱 화면 2장 고르기'}).waitFor();
      await nav('팀');
      await click(p,'담은 준비 보기');
      assert.equal(await p.locator('.task').filter({hasText:'좋은 앱 화면'}).count(),1);
      await nav('알림함');
      await click(p,/친구 요청이 왔어요/);
      await click(p,'수락');
      await btn(p,/서윤 님과 채팅/).waitFor();
      await click(p,'서윤 친구 관리');
      await dialog.getByLabel('나만 보는 메모').fill('우리 동네 책방');
      await click(dialog,'메모 저장');
      await search('친구 이름·내 메모 검색').fill('책방');
      assert.equal(await p.locator('.contact').count(),1);
      await click(p,/서윤 님과 채팅/);
      await p.getByLabel('메시지',{exact:true}).fill('같이 읽어요!');
      await click(p,'보내기');
      await p.getByText('같이 읽어요!').waitFor();
      await click(p,'대화에서 응원');
      await click(dialog,'함께해서 든든해요!');
      await nav('알림함');
      await click(p,/응원 고마워요!/);
      await p.getByText('응원 고마워요!',{exact:true}).waitFor();
      await preset('많음');
      await preset('보통');
      await p.getByText('같이 읽어요!').waitFor();
      await p.reload();
      await btn(p,/서윤 님과 채팅/).waitFor();
      await click(p,/서윤 님과 채팅/);
      await p.getByText('같이 읽어요!').waitFor();
    }
    assert.deepEqual(row.errors,[]);
    assert.deepEqual(row.unexpected,[]);
    row.passed = true;
  } catch (error) {
    row.failure = error.message.slice(0,500);
    row.debug = (await p.locator('body').innerText().catch(()=>'')).slice(-450);
    await p.screenshot({path:resolve(out,name+'-failure.png')}).catch(()=>{});
  } finally { await ctx.close(); }
  console.log(name,row.passed?'PASS':row.failure);
  writeFileSync(resolve(out,name+'.json'),JSON.stringify(row,null,2)+'\n');
  return row;
}
for (const [engine,type] of Object.entries({chrome:chromium,webkit})) {
  if (engineFilter && engine!==engineFilter) continue;
  const browser=await type.launch(engine==='chrome'?{channel:'chrome',args:['--disable-background-networking','--disable-sync']}:{});
  try {
    for(const [w,h] of viewport){
      if(widthFilter && w!==Number(widthFilter))continue;
      rows.push(...await Promise.all(Object.keys(states).map(mode=>run(browser,engine,w,h,mode))));
    }
  } finally {await browser.close();}
}
assert(rows.length);
const summary = { hash:createHash('sha256').update(readFileSync(resolve(dist,'demo.html'))).digest('hex'),
  passed:rows.filter(r=>r.passed).length,total:rows.length,rows };
writeFileSync(resolve(out,'results.json'),JSON.stringify(summary,null,2)+'\n');
if(summary.passed!==summary.total) process.exitCode=1;
