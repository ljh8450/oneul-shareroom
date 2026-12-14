import assert from 'node:assert/strict';
import { resolve } from 'node:path';

const heading = (tab, name) => tab.getByRole('heading', { name, exact: true });
const button = (tab, name) => tab.getByRole('button', { name, exact: true });
const link = (tab, name) => tab.getByRole('link', { name, exact: true });
const field = (tab, name) => tab.getByLabel(name, { exact: true });
const text = (tab, value) => tab.getByText(value, { exact: true });
const summary = '격리 수준의 차이와 다음 실습을 정리했습니다.';
const originalUrl = 'https://study.example.test/template';
const focused = locator => locator.evaluate(element => element === document.activeElement);
const refreshSession = tab => tab.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));

export async function exerciseMeetings({ leader, member, team, address, output, page, signIn, openLink, invite, browser, oidc, allowExternal }) {
  const api = address + '/api' + new URL(team).pathname;
  const shot = (tab, file) => tab.screenshot({ path: resolve(output, file), fullPage: true });
  const active = tab => tab.getByRole('region', { name: '현재 회차' });

  let release;
  const loading = new Promise(resolve => { release = resolve; });
  await leader.route(api + '/meetings', async route => {
    await loading;
    await route.fulfill({ status: 503, json: { code: 'SERVER_ERROR' } });
  }, { times: 1 });
  await leader.goto(team);
  try {
    await text(leader, '회차와 자료를 불러오고 있어요.').waitFor();
  } finally {
    release();
  }
  await button(leader, '회차 다시 불러오기').click();
  await leader.bringToFront();
  await button(leader, '첫 회차 만들기').click();
  const meetingTitle = field(leader, '회차 제목');
  const draftStart = field(leader, '시작 시각 (서울 기준)');
  const draftLink = field(leader, '외부 회의 링크');
  const preparation = field(leader, '준비 제목');
  const day = new Date(Date.now() + 12 * 86_400_000).toISOString().slice(0, 10);

  async function fillDraft() {
    await meetingTitle.fill('트랜잭션 격리 수준');
    await draftStart.fill(day + 'T20:00');
    await draftLink.fill('https://study.example.test/meeting');
    await button(leader, '준비 추가').click();
    await preparation.fill('격리 수준 비교');
  }

  async function checkDraft() {
    await meetingTitle.waitFor();
    assert.equal(await meetingTitle.inputValue(), '트랜잭션 격리 수준');
    assert.equal(await draftStart.inputValue(), day + 'T20:00');
    assert.equal(await draftLink.inputValue(), 'https://study.example.test/meeting');
    assert.equal(await preparation.inputValue(), '격리 수준 비교');
  }

  assert.equal(await focused(meetingTitle), true);
  await fillDraft();
  const teamRechecked = leader.waitForResponse(response => response.url() === api && response.ok());
  await refreshSession(leader);
  await teamRechecked;
  await checkDraft();

  await leader.route(api, route => route.fulfill({ status: 503, json: { code: 'SERVER_ERROR' } }), { times: 1 });
  await refreshSession(leader);
  await heading(leader, '팀을 불러오지 못했어요').waitFor();
  assert.equal(await meetingTitle.isVisible(), false);
  await button(leader, '다시 시도').click();
  await checkDraft();
  console.log('PASS new meeting draft survives successful session refresh and recovery from a temporary team query failure');

  await leader.route(api, async route => {
    const response = await route.fetch();
    const data = await response.json();
    await route.fulfill({ response, json: { ...data, team: { ...data.team, role: 'MEMBER' } } });
  }, { times: 1 });
  await refreshSession(leader);
  await button(leader, '팀 탈퇴').waitFor();
  assert.equal(await meetingTitle.count(), 0);
  await refreshSession(leader);
  await button(leader, '첫 회차 만들기').click();
  assert.equal(await meetingTitle.inputValue(), '');
  await fillDraft();

  await leader.route(api, route => route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } }), { times: 1 });
  await refreshSession(leader);
  await heading(leader, '팀을 열 수 없어요').waitFor();
  assert.equal(await meetingTitle.count(), 0);
  await refreshSession(leader);
  await button(leader, '첫 회차 만들기').click();
  assert.equal(await meetingTitle.inputValue(), '');
  assert.equal(await draftStart.inputValue(), '');
  assert.equal(await draftLink.inputValue(), '');
  assert.equal(await preparation.count(), 0);
  console.log('PASS new meeting form disappears after loss of leader role or team access and does not restore the old draft');

  await meetingTitle.fill('트랜잭션 격리 수준');
  await button(leader, '준비 추가').click();
  assert.equal(await focused(preparation), true);
  await preparation.fill('격리 수준 비교');
  await button(leader, '회차 생성').click();
  await heading(leader, '트랜잭션 격리 수준').waitFor();
  const detail = leader.url();
  const detailApi = address + '/api' + new URL(detail).pathname;
  assert.equal(await focused(heading(leader, '트랜잭션 격리 수준')), true);
  await text(leader, '멤버 초대와 발표 방법').click();
  await link(leader, '팀 홈에서 초대하기').waitFor();
  const welcome = leader.getByRole('region', {name:'시작 안내'});
  await welcome.getByText(/이전 링크가 취소/).waitFor();
  await welcome.getByText(/발표자료 인터뷰.*이 버전 공유/).waitFor();
  await leader.screenshot({ path: resolve(output, 'leader-help.png') });
  await button(leader, '안내 건너뛰기').click();
  await link(leader, '‹ 데이터베이스 스터디').click();
  await active(leader).getByText('격리 수준 비교').waitFor();
  await shot(leader, '06-meeting-team-home-desktop.png');
  await link(leader, '회차 상세').click();
  await heading(leader, '트랜잭션 격리 수준').waitFor();
  await leader.goBack();
  await active(leader).getByText('격리 수준 비교').waitFor();
  await leader.goForward();
  await heading(leader, '트랜잭션 격리 수준').waitFor();
  assert.equal(leader.url(), detail);

  await button(leader, '일정 확정').click();
  const start = field(leader, '시작 시각 (서울 기준)');
  assert.equal(await focused(start), true);
  await start.fill(day + 'T20:00');
  await field(leader, '외부 회의 링크').fill('https://study.example.test/meeting');
  await button(leader, '일정 저장').click();
  await text(leader, '회차 일정을 저장했어요.').waitFor();
  if (process.env.SHAREROOM_MOBILE_HELP_SMOKE === '1') {
    const { exerciseMobileHelp } = await import('./mobile-help-browser-smoke.mjs');
    await exerciseMobileHelp({ browser, detail, oidc, output });
  }
  const desktop = await page({ width: 1366, height: 900 });
  await openLink(desktop, invite);
  await heading(desktop, '팀 초대').waitFor();
  await signIn(desktop, 'b');
  await button(desktop, '초대 수락').click();
  await text(desktop, '내 준비 확인 방법').click();
  await active(desktop).getByText('격리 수준 비교').waitFor();
  await desktop.screenshot({ path: resolve(output, 'member-help.png') });
  await button(desktop, '안내 건너뛰기').click();
  await link(desktop, '회차 상세').click();
  await desktop.getByRole('region', { name: '회차 준비' }).getByText('격리 수준 비교').waitFor();
  await desktop.reload();
  await heading(desktop, '트랜잭션 격리 수준').waitFor();
  assert.equal(await desktop.getByRole('region', { name: '시작 안내' }).count(), 0);
  for (const [tab, guide] of [[desktop, '멤버 · 회차 준비 확인'], [leader, '팀장 · 초대와 발표']]) {
    await link(tab, '프로필 설정').click();
    await text(tab, guide).click();
    await link(tab.locator('details[open]').filter({hasText:guide}), '고객센터').click();
    await heading(tab, '문의 등록').waitFor();
    await heading(tab, '내 문의').waitFor();
    await tab.goBack();
    await heading(tab, '팀 이용 도움말').waitFor();
    await tab.goBack();
    await heading(tab, '트랜잭션 격리 수준').waitFor();
  }
  // The expiry fixture expects exactly one remaining session for member B.
  await button(desktop, '로그아웃').click();
  await desktop.getByText('로그아웃했어요.').waitFor();
  await desktop.context().close();
  console.log('PASS desktop member invite return, preparations, role help, support and back navigation');
  await member.goto(detail);
  await heading(member, '트랜잭션 격리 수준').waitFor();
  assert.equal(await button(member, '일정 편집').count(), 0);
  assert.equal(await link(member, '회차 마무리').count(), 0);
  assert.equal(await link(member, '외부 회의 열기 ↗').getAttribute('href'), 'https://study.example.test/meeting');
  await member.locator('time[datetime="' + day + 'T11:00:00Z"]').first().waitFor();

  async function updateOutsideEditor(hour) {
    const snapshot = (await (await leader.request.get(detailApi)).json()).meeting;
    const csrf = (await (await leader.request.get(address + '/api/csrf')).json()).token;
    const response = await leader.request.put(detailApi + '/schedule', {
      headers: { 'X-CSRF-TOKEN': csrf },
      data: { expectedVersion: snapshot.version, startsAt: day + 'T' + hour + ':00:00+09:00', callUrl: snapshot.callUrl },
    });
    assert.equal(response.status(), 200);
  }
  await button(leader, '일정 편집').click();
  await start.fill(day + 'T22:00');
  await updateOutsideEditor('21');
  await button(leader, '일정 저장').click();
  await leader.getByRole('alert').filter({ hasText: '최신 상태를 확인' }).waitFor();
  assert.equal(await start.inputValue(), day + 'T22:00');
  await button(leader, '최신 일정 확인').click();
  await leader.getByText('최신 일정을 불러왔어요.', { exact: false }).waitFor();
  assert.equal(await start.inputValue(), day + 'T22:00');
  await button(leader, '일정 저장').click();
  await text(leader, '회차 일정을 저장했어요.').waitFor();
  await member.reload();
  await member.locator('time[datetime="' + day + 'T13:00:00Z"]').first().waitFor();
  console.log('PASS AT-09 current schedule across sessions and stale edits retaining input');

  async function addMaterial(name, url) {
    await button(member, '원문 링크 추가').click();
    await field(member, '자료 제목').fill(name);
    await field(member, '자료 유형').selectOption('TEMPLATE');
    await field(member, 'HTTPS 원문 주소').fill(url);
    await button(member, '자료 등록').click();
    await member.getByRole('checkbox', { name, exact: true }).waitFor();
  }
  await button(member, '자료').click();
  await addMaterial('발표 양식', originalUrl);
  await addMaterial('별도 참고 문서', 'https://study.example.test/other');
  await member.bringToFront();
  await member.getByRole('checkbox', { name: '발표 양식', exact: true }).check();
  await member.evaluate(() => Object.defineProperty(navigator, 'clipboard', {
    configurable: true, value: { writeText: () => Promise.reject(new Error('Clipboard denied')) },
  }));
  await button(member, '선택한 링크 복사 · 1건').click();
  await text(member, '링크를 선택했어요. 직접 복사해 주세요.').waitFor();
  const copy = field(member, '직접 복사할 링크');
  assert.equal(await copy.inputValue(), originalUrl);
  assert.equal(await copy.evaluate(input => input === document.activeElement && input.selectionEnd === input.value.length), true);
  await shot(member, '07-meeting-copy-mobile.png');
  await member.evaluate(() => Reflect.deleteProperty(navigator, 'clipboard'));
  await member.context().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: address });
  await button(member, '선택한 링크 복사 · 1건').click();
  await text(member, '선택한 링크를 복사했어요.').waitFor();
  assert.equal(await member.evaluate(() => navigator.clipboard.readText()), originalUrl);
  await member.context().route(originalUrl, route => route.fulfill({ status: 403, contentType: 'text/html; charset=utf-8',
    body: '<!doctype html><html lang="ko"><meta charset="utf-8"><h1>원문 접근 권한이 필요합니다</h1></html>' }));
  allowExternal(member);
  const popup = member.context().waitForEvent('page');
  const denied = member.context().waitForEvent('response', { predicate: response => response.url() === originalUrl });
  await link(member, '발표 양식 원문 열기 (새 탭)').click();
  const original = await popup;
  assert.equal((await denied).status(), 403);
  original.setDefaultTimeout(12_000);
  await heading(original, '원문 접근 권한이 필요합니다').waitFor();
  await original.close();
  await member.bringToFront();
  await heading(member, '트랜잭션 격리 수준').waitFor();
  await text(member, '원문에 접근할 수 없나요?').click();
  await member.getByText('원문 서비스에서 권한을 요청하거나', { exact: false }).waitFor();
  assert.equal(member.url(), detail);
  console.log('PASS AT-05 source, selected-only copy, clipboard fallback and returning from external denial');

  await leader.goto(detail);
  const csrf = (await (await leader.request.get(address + '/api/csrf')).json()).token;
  for (let index = 1; index <= 49; index++) {
    const registered = await leader.request.post(detailApi + '/materials', {
      headers: { 'X-CSRF-TOKEN': csrf, 'Idempotency-Key': crypto.randomUUID() },
      data: { title: '최근 자료 ' + index, kind: 'REFERENCE', url: 'https://study.example.test/recent-' + index },
    });
    assert.equal(registered.status(), 201);
  }
  const { materials: currentMaterials } = await (await leader.request.get(detailApi)).json();
  assert.equal(currentMaterials.length, 51);
  const originalMaterial = currentMaterials.find(material => material.title === '발표 양식');
  assert.ok(originalMaterial);
  const { items: recentMaterials } = await (await leader.request.get(api + '/materials')).json();
  assert.equal(recentMaterials.length, 50);
  assert.equal(recentMaterials.some(material => material.id === originalMaterial.id), false);

  await link(leader, '회차 마무리').click();
  await heading(leader, '회차 마무리').waitFor();
  const finalizeUrl = leader.url();
  const carryToggle = leader.locator('summary').filter({ hasText: '다음 회차에 가져올 자료' });
  assert.match(await carryToggle.innerText(), /0건 선택/);
  await carryToggle.click();
  const carryChoices = leader.getByRole('group', { name: '다음 회차에 가져올 자료' }).getByRole('checkbox');
  const originalChoice = carryChoices.and(leader.getByRole('checkbox', { name: /발표 양식/ }));
  assert.equal(await carryChoices.count(), 51);
  assert.equal(await originalChoice.count(), 1);
  assert.equal(await originalChoice.and(carryChoices.first()).count(), 1);
  const summaryInput = field(leader, '이번 회차 요약');
  await summaryInput.fill(summary);
  await field(leader, '다음 회차 제목').fill('인덱스 실행 계획');
  await originalChoice.check();
  await carryToggle.click();
  assert.match(await carryToggle.innerText(), /1건 선택/);
  await carryToggle.click();
  assert.ok(await originalChoice.isChecked());
  await button(leader, '준비 추가').click();
  await field(leader, '준비 제목').fill('실습 문제 한 개 풀기');
  await field(leader, '담당자').selectOption({ label: '김가을' });
  await member.bringToFront();
  const sessionChecked = leader.waitForResponse(response => new URL(response.url()).pathname === '/api/me');
  await leader.bringToFront();
  await refreshSession(leader);
  await sessionChecked;
  await summaryInput.waitFor();
  assert.equal(await summaryInput.inputValue(), summary);
  assert.equal(await field(leader, '준비 제목').inputValue(), '실습 문제 한 개 풀기');
  await updateOutsideEditor('23');
  await button(leader, '마무리 저장').click();
  await leader.getByRole('alert').filter({ hasText: '최신 상태를 확인' }).waitFor();
  assert.equal(await summaryInput.inputValue(), summary);
  await button(leader, '저장 결과 확인').click();
  await leader.getByText('최신 상태를 불러왔어요.', { exact: false }).waitFor();
  assert.equal(await summaryInput.inputValue(), summary);

  const keys = [];
  const requestBodies = [];
  const statuses = [];
  await leader.route(detailApi + '/finalize', async route => {
    keys.push(route.request().headers()['idempotency-key']);
    requestBodies.push(route.request().postData());
    const upstream = await route.fetch();
    statuses.push(upstream.status());
    if (statuses.length === 1) await route.fulfill({ status: 502, json: { code: 'SERVER_ERROR' } });
    else await route.fulfill({ response: upstream });
  });
  await button(leader, '다시 저장').click();
  await leader.getByRole('button', { name: '저장 결과 확인', exact: true }).and(leader.locator(':enabled')).waitFor();
  assert.equal(await summaryInput.inputValue(), summary);
  assert.equal(await focused(button(leader, '저장 결과 확인')), true);
  await shot(leader, '08-meeting-finalization-recovery-desktop.png');

  for (const [url, errorHeading] of [
    [address + '/api/me', '연결을 확인해 주세요'],
    [api, '회차를 다시 불러오지 못했어요'],
    [detailApi, '회차를 다시 불러오지 못했어요'],
    [api + '/materials', '회차를 다시 불러오지 못했어요'],
  ]) {
    await leader.route(url, route => route.fulfill({ status: 503, json: { code: 'SERVER_ERROR' } }), { times: 1 });
    await refreshSession(leader);
    await heading(leader, errorHeading).waitFor();
    assert.equal(await summaryInput.isVisible(), false);
    await button(leader, '다시 시도').click();
    await button(leader, '저장 결과 확인').waitFor();
    assert.equal(await summaryInput.inputValue(), summary);
    assert.equal(await field(leader, '다음 회차 제목').inputValue(), '인덱스 실행 계획');
    assert.equal(await field(leader, '준비 제목').inputValue(), '실습 문제 한 개 풀기');
    assert.equal(await leader.getByRole('checkbox', { name: /발표 양식/ }).isChecked(), true);
  }

  await button(leader, '저장 결과 확인').click();
  await button(leader, '같은 요청으로 확인').click();
  await leader.waitForURL(detail);
  await text(leader, summary).waitFor();
  assert.equal(leader.url(), detail);
  assert.deepEqual(statuses, [201, 200]);
  assert.equal(Boolean(keys[0] && keys[0] === keys[1]), true);
  assert.equal(requestBodies[0], requestBodies[1]);
  await leader.unroute(detailApi + '/finalize');

  await member.goto(detail);
  await text(member, summary).waitFor();
  await link(member, '다음 회차 보기').click();
  await heading(member, '인덱스 실행 계획').waitFor();
  const next = member.url();
  await text(member, '일정 미정').waitFor();
  await button(member, '준비').click();
  await text(member, '실습 문제 한 개 풀기').waitFor();
  await button(member, '자료').click();
  await member.getByRole('checkbox', { name: '발표 양식', exact: true }).waitFor();
  assert.equal(await member.getByRole('checkbox', { name: '별도 참고 문서', exact: true }).count(), 0);
  const nextApi = address + '/api' + new URL(next).pathname;
  const { materials: nextMaterials } = await (await member.request.get(nextApi)).json();
  assert.deepEqual(nextMaterials, [originalMaterial]);
  await assertViewport(member, 390);
  await shot(member, '09-next-meeting-mobile.png');
  await member.reload();
  await heading(member, '인덱스 실행 계획').waitFor();
  await button(member, '자료').click();
  await link(member, '트랜잭션 격리 수준').click();
  await text(member, summary).waitFor();
  assert.equal(member.url(), detail);
  console.log('PASS AT-07 and AT-08 successor, stable request keys and input after a lost response and refresh failures');

  await leader.goto(next + '/finalize');
  await carryToggle.click();
  await heading(leader, '회차 마무리').waitFor();
  assert.equal(await carryChoices.count(), 51);
  assert.equal(await originalChoice.and(carryChoices.first()).count(), 1);
  await originalChoice.check();
  await leader.goto(detail);
  console.log('PASS 51 public materials: current and inherited materials can be carried forward with their original source, with no duplicate choices');

  const dialog = leader.getByRole('dialog');
  const modal = leader.locator('dialog:modal');
  async function checkDialogRefresh(url, errorHeading) {
    let releaseResponse;
    const responseBlocked = new Promise(resolve => { releaseResponse = resolve; });
    await leader.route(url, async route => {
      await responseBlocked;
      await route.fulfill({ status: 503, json: { code: 'SERVER_ERROR' } });
    }, { times: 1 });
    const request = leader.waitForRequest(request => request.url() === url && request.method() === 'GET');
    try {
      await dialog.waitFor();
      await refreshSession(leader);
      await request;
      await modal.waitFor({ state: 'detached' });
    } finally {
      releaseResponse();
    }
    await heading(leader, errorHeading).waitFor();
    assert.equal(await modal.count(), 0);
    await button(leader, '다시 시도').click();
    await modal.waitFor();
  }

  const openRevoke = button(leader, '발표 양식 공개 철회');
  await openRevoke.click();
  await dialog.waitFor();
  assert.equal(await focused(dialog.getByRole('button', { name: '돌아가기' })), true);
  await leader.keyboard.press('Escape');
  await dialog.waitFor({ state: 'hidden' });
  await openRevoke.click();
  await checkDialogRefresh(detailApi, '회차를 다시 불러오지 못했어요');
  await leader.route(detailApi, route => route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } }), { times: 1 });
  await refreshSession(leader);
  await heading(leader, '회차를 열 수 없어요').waitFor();
  assert.equal(await modal.count(), 0);
  await leader.reload();
  await openRevoke.waitFor();
  assert.equal(await modal.count(), 0);
  await openRevoke.click();
  await dialog.getByRole('button', { name: '공개 철회' }).click();
  await text(leader, '자료의 공개를 철회했어요.').waitFor();
  for (const url of [detail, next, team]) {
    await member.goto(url);
    if (url === team) await field(member, '팀 보기 더보기').selectOption('자료');
    else await button(member, '자료').click();
    await heading(member, url === team ? '팀 자료' : '회차 자료').waitFor();
    assert.equal(await member.getByRole('checkbox', { name: '발표 양식', exact: true }).count(), 0);
  }
  await leader.goto(next + '/finalize');
  await carryToggle.click();
  await heading(leader, '회차 마무리').waitFor();
  assert.equal(await carryChoices.count(), 50);
  assert.equal(await originalChoice.count(), 0);
  console.log('PASS AT-06 revoked material is hidden in past, next and team views and carry-forward choices');

  const lateTitle = '첫 회차 보완 자료';
  const lateUrl = 'https://study.example.test/completed-meeting-material';
  await leader.goto(detail);
  await text(leader, '마무리 완료').waitFor();
  await button(leader, '원문 링크 추가').click();
  const lateTitleInput = field(leader, '자료 제목');
  await lateTitleInput.waitFor();
  assert.equal(await focused(lateTitleInput), true);
  await lateTitleInput.fill(lateTitle);
  await field(leader, 'HTTPS 원문 주소').fill(lateUrl);
  await button(leader, '자료 등록').click();
  await leader.getByRole('checkbox', { name: lateTitle, exact: true }).waitFor();
  await leader.reload();
  await leader.getByRole('checkbox', { name: lateTitle, exact: true }).waitFor();
  await text(leader, summary).waitFor();

  await member.goto(next);
  await link(member, '이전 회차 보기').click();
  await button(member, '자료').click();
  const lateLink = link(member, lateTitle + ' 원문 열기 (새 탭)');
  await lateLink.waitFor();
  assert.equal(member.url(), detail);
  assert.equal(await button(member, '원문 링크 추가').count(), 0);
  const lateItem = member.getByRole('listitem').filter({ has: lateLink });
  assert.equal(new URL(await link(lateItem, '트랜잭션 격리 수준').getAttribute('href'), address).href, detail);
  await member.context().route(lateUrl, route => route.fulfill({
    contentType: 'text/html; charset=utf-8',
    body: '<!doctype html><html lang="ko"><meta charset="utf-8"><h1>보완된 첫 회차 원문</h1></html>',
  }));
  allowExternal(member);
  const latePopup = member.context().waitForEvent('page');
  await lateLink.click();
  const openedMaterial = await latePopup;
  await heading(openedMaterial, '보완된 첫 회차 원문').waitFor({ timeout: 12_000 });
  await openedMaterial.close();
  assert.equal(member.url(), detail);
  console.log('PASS #39 leader adds a source to a completed meeting and member opens it through the next meeting');

  await leader.setViewportSize({ width: 390, height: 844 });
  await leader.goto(next);
  await button(leader, '회차 취소').click();
  await checkDialogRefresh(address + '/api/me', '연결을 확인해 주세요');
  await dialog.getByRole('button', { name: '회차 취소' }).click();
  await text(leader, '회차를 취소했어요.').waitFor();
  assert.equal(await button(leader, '원문 링크 추가').count(), 0);
  await assertViewport(leader, 390);
  await leader.setViewportSize({ width: 1440, height: 900 });
  await member.goto(next);
  await text(member, '취소').waitFor();
  await member.goto(team);
  await active(member).getByText('열린 회차가 없어요.').waitFor();
  await field(member, '팀 보기 더보기').selectOption('지난 회차');
  await heading(member, '지난 회차').waitFor();
  console.log('PASS meeting confirmation dialogs close during refresh and on error, reopen after retry, and clear on access denial');
  console.log('PASS AT-09 mobile cancellation, canceled direct URL and history');
  await member.goto(detail);
  await text(member, summary).waitFor();
  await leader.goto(team);
  await heading(leader, '데이터베이스 스터디').waitFor();

  return {
    async checkRevokedView(tab) {
      await tab.bringToFront();
      await refreshSession(tab);
      await heading(tab, '회차를 열 수 없어요').waitFor();
      assert.equal(await text(tab, summary).count(), 0);
      console.log('PASS existing meeting view clears after the member loses access');
    },
    async checkDenied(tab) {
      await tab.goto(detail);
      await heading(tab, '회차를 열 수 없어요').waitFor();
      assert.equal(await text(tab, summary).count(), 0);
      assert.equal(await focused(heading(tab, '회차를 열 수 없어요')), true);
      await tab.goto(finalizeUrl);
      await heading(tab, '회차를 열 수 없어요').waitFor();
      assert.equal(await field(tab, '이번 회차 요약').count(), 0);
      console.log('PASS removed/switched account cannot see meeting records or finalization drafts');
    },
  };
}

async function assertViewport(tab, width) {
  assert.equal(await tab.evaluate(() => document.documentElement.scrollWidth), width);
}
