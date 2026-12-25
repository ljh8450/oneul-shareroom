import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const role = (tab, type, name) => tab.getByRole(type, { name, exact: true });
const button = (tab, name) => role(tab, 'button', name);
const heading = (tab, title) => role(tab, 'heading', title);
const field = (tab, name) => tab.getByLabel(name, { exact: true });
const exact = (tab, label) => tab.getByText(label, { exact: true });
const preparation = (tab, title) => role(tab, 'region', '회차 준비').getByRole('listitem')
  .filter({ has: exact(tab, title) });
const task = (tab, title) => role(tab, 'article', title);
const failure = { status: 503, json: { code: 'SERVER_ERROR' } };

async function expectFocus(tab, locator) {
  await locator.waitFor();
  await tab.waitForFunction(node => node === document.activeElement, await locator.elementHandle());
}

async function keyboardOpen(tab) {
  const add = button(tab, '준비 추가');
  await add.waitFor();
  for (let index = 0; index < 35 && !await add.evaluate(node => node === document.activeElement); index++) {
    await tab.keyboard.press('Tab');
  }
  await expectFocus(tab, add);
  await tab.keyboard.press('Enter');
  const title = field(tab, '준비 제목');
  await expectFocus(tab, title);
  return title;
}

export async function exercisePreparationAddition({ page, signIn, expire, address, output }) {
  const desktop = { width: 1440, height: 900 };
  const mobile = { width: 390, height: 844 };
  const leader = await page(desktop);
  const mobileLeader = await page(mobile);
  const member = await page(mobile);
  const desktopMember = await page(desktop);
  await Promise.all([[leader, 'a'], [mobileLeader, 'a'], [member, 'b'], [desktopMember, 'b']].map(async ([tab, account]) => {
    await tab.goto(address + '/teams');
    await signIn(tab, account);
    await heading(tab, '내 팀').waitFor();
  }));

  async function write(tab, path, data, expected, { method = 'POST', keyed = false } = {}) {
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    const headers = { 'X-CSRF-TOKEN': token };
    if (keyed) headers['Idempotency-Key'] = randomUUID();
    const response = await tab.request.fetch(address + path, { method, data, headers });
    assert.equal(response.status(), expected, path);
    return expected === 204 ? null : response.json();
  }

  const team = await write(leader, '/api/teams', { name: '기존 회차 준비 보완 스터디' }, 201, { keyed: true });
  const teamApi = '/api/teams/' + team.id;
  const meetings = teamApi + '/meetings';
  const meetingBody = { title: '다음 스터디 준비', startsAt: null, callUrl: null, preparations: [] };
  const meeting = await write(leader, meetings, meetingBody, 201);
  const meetingApi = meetings + '/' + meeting.id;
  const detail = address + meetingApi.slice('/api'.length);
  const addApi = address + meetingApi + '/preparations';
  const common = '다 같이 읽을 글';
  const assigned = '멤버 질문 정리';
  const privateMemo = '스터디 전 문단 세 개 읽기';
  const day = new Date(Date.now() + 4 * 86_400_000).toISOString().slice(0, 10);
  const firstStart = day + 'T11:00:00Z';
  const movedStart = day + 'T12:00:00Z';
  const fixedDue = day + 'T09:00:00Z';

  async function invite(tab) {
    const issued = await write(leader, teamApi + '/invitations', null, 201);
    const token = new URL(issued.inviteUrl, address).hash.split('=')[1];
    assert.ok(token);
    await write(tab, '/api/invitations/accept', { token }, 200);
    const { members } = await (await leader.request.get(address + teamApi)).json();
    return members.find(person => person.displayName === '김가을').membershipId;
  }

  const memberId = await invite(member);
  await leader.goto(detail);
  await heading(leader, meetingBody.title).waitFor();
  let title = await keyboardOpen(leader);
  await button(leader, '입력 닫기').click();
  await expectFocus(leader, button(leader, '준비 추가'));
  await leader.keyboard.press('Enter');
  await expectFocus(leader, title);
  await title.fill(common);
  const requests = [];
  await leader.route(addApi, async route => {
    const upstream = await route.fetch();
    assert.equal(upstream.status(), 201);
    await route.abort('failed');
  }, { times: 1 });
  leader.on('request', request => {
    if (request.url() === addApi && request.method() === 'POST') {
      requests.push({ key: request.headers()['idempotency-key'], body: request.postData() });
    }
  });
  await leader.screenshot({ path: resolve(output, '38-add-preparation-desktop.png'), fullPage: true });
  await button(leader, '준비 저장').click();
  await expectFocus(leader, button(leader, '다시 저장'));
  assert.equal(await title.inputValue(), common);
  const replay = leader.waitForResponse(response => response.url() === addApi && response.status() === 200);
  await leader.keyboard.press('Enter');
  await replay;
  await preparation(leader, common).getByText(/기한 미정/).waitFor();
  await expectFocus(leader, button(leader, '준비 추가'));
  assert.ok(requests[0].key);
  assert.deepEqual(requests[0], requests[1]);
  await leader.reload();
  await preparation(leader, common).waitFor();
  assert.equal(await preparation(leader, common).count(), 1);
  assert.equal(leader.url(), detail);
  console.log('PASS #38 desktop keyboard, unscheduled common preparation, lost 201 and same-key single-row replay');

  await write(leader, meetingApi + '/schedule', { startsAt: firstStart, callUrl: null, expectedVersion: 1 }, 200, { method: 'PUT' });
  await mobileLeader.goto(detail);
  await button(mobileLeader, '준비').click();
  await button(mobileLeader, '준비 추가').click();
  title = field(mobileLeader, '준비 제목');
  await expectFocus(mobileLeader, title);
  await title.fill(assigned);
  await field(mobileLeader, '담당자').selectOption(memberId);
  assert.equal(await button(mobileLeader, '회차 시작까지').getAttribute('aria-pressed'), 'true');
  await button(mobileLeader, '직접 지정').click();
  await field(mobileLeader, '준비 기한 (서울 기준)').fill(day + 'T18:00');
  assert.equal(await mobileLeader.evaluate(() => document.documentElement.scrollWidth), mobile.width);
  await mobileLeader.screenshot({ path: resolve(output, '38-add-preparation-mobile.png'), fullPage: true });
  await mobileLeader.route(addApi, route => route.fulfill(failure), { times: 1 });
  await button(mobileLeader, '준비 저장').click();
  await expectFocus(mobileLeader, button(mobileLeader, '다시 저장'));
  assert.equal(await title.inputValue(), assigned);
  assert.equal(await field(mobileLeader, '담당자').inputValue(), memberId);
  assert.equal(await field(mobileLeader, '준비 기한 (서울 기준)').inputValue(), day + 'T18:00');
  await button(mobileLeader, '다시 저장').click();
  await preparation(mobileLeader, assigned).waitFor();
  await mobileLeader.reload();
  await button(mobileLeader, '준비').click();
  await preparation(mobileLeader, assigned).waitFor();
  assert.equal(await preparation(mobileLeader, assigned).count(), 1);
  assert.equal(mobileLeader.url(), detail);
  console.log('PASS #38 narrow Chrome assigned preparation and fixed deadline survive a 503 and reload');

  async function capture(tab, label) {
    await tab.goto(detail);
    if (tab.viewportSize().width <= 640) await button(tab, '준비').click();
    const item = preparation(tab, label);
    await item.waitFor();
    assert.equal(await button(tab, '준비 추가').count(), 0);
    await button(item, '내 오늘에 담기').click();
    await tab.waitForURL(url => url.pathname === '/today' && url.hash.startsWith('#task-'));
    return new URL(tab.url()).hash;
  }

  const commonTask = await capture(member, common);
  assert.equal(await capture(member, common), commonTask);
  const fixedTask = await capture(desktopMember, assigned);
  assert.equal(await capture(desktopMember, assigned), fixedTask);
  await member.goto(address + '/today' + commonTask);
  const saved = task(member, common);
  const showDetails = saved.locator('.preparation-toggle[aria-expanded="false"]');
  await showDetails.click();
  await field(saved, '개인 메모').fill(privateMemo);
  await button(saved, '메모 저장').click();
  await exact(saved, '메모를 저장했어요.').waitFor();
  await role(saved, 'checkbox', '완료').click();
  await exact(saved, '완료로 표시했어요.').waitFor();
  await write(leader, meetingApi + '/schedule', { startsAt: movedStart, callUrl: null, expectedVersion: 2 }, 200, { method: 'PUT' });
  await member.reload();
  await saved.locator('time[datetime="' + movedStart + '"]').waitFor();
  assert.equal(await task(member, common).count(), 1);
  assert.equal(await role(saved, 'checkbox', '완료').isChecked(), true);
  await showDetails.click();
  assert.equal(await field(saved, '개인 메모').inputValue(), privateMemo);
  await desktopMember.reload();
  await task(desktopMember, assigned).locator('time[datetime="' + fixedDue + '"]').waitFor();
  assert.equal(await task(desktopMember, assigned).count(), 1);
  await member.screenshot({ path: resolve(output, '38-member-today-mobile.png'), fullPage: true });
  console.log('PASS #38 separate member contexts capture only one task each and retain memo, completion, and fixed deadline after reschedule');

  await leader.goto(detail);
  await button(leader, '준비 추가').click();
  title = field(leader, '준비 제목');
  await title.fill('담당 변경이 필요한 준비');
  await field(leader, '담당자').selectOption(memberId);
  await write(mobileLeader, teamApi + '/members/' + memberId, null, 204, { method: 'DELETE' });
  await button(leader, '준비 저장').click();
  await exact(leader, '담당자가 팀에서 제외됐어요. 담당자를 다시 선택해 주세요.').waitFor();
  assert.equal(await title.inputValue(), '담당 변경이 필요한 준비');
  assert.equal(await button(leader, '준비 저장').isDisabled(), true);
  await field(leader, '담당자').selectOption('');
  await button(leader, '준비 저장').click();
  await preparation(leader, '담당 변경이 필요한 준비').waitFor();
  await member.reload();
  await saved.waitFor();
  await showDetails.click();
  assert.equal(await role(saved, 'link', '출처 회차 열기').count(), 0);
  assert.equal(await saved.locator('time[datetime]').count(), 0);
  assert.equal(await role(saved, 'checkbox', '완료').isChecked(), true);
  assert.equal(await field(saved, '개인 메모').inputValue(), privateMemo);
  console.log('PASS #38 stale assignee is rejected, draft is retained, and removed member loses team source only');

  async function beginDraft(tab, label) {
    await button(tab, '준비 추가').click();
    await field(tab, '준비 제목').fill(label);
  }

  await beginDraft(leader, '마무리와 겹친 준비');
  const finalized = await write(mobileLeader, meetingApi + '/finalize', {
    expectedVersion: 3, summary: '준비 검증 마무리', nextMeeting: { ...meetingBody, title: '취소 검증 회차', materialIds: [] },
  }, 201, { keyed: true });
  await button(leader, '준비 저장').click();
  await exact(leader, '회차가 마무리되어 준비를 추가할 수 없어요.').waitFor();
  await exact(leader, '마무리 완료').waitFor();
  const nextApi = meetings + '/' + finalized.nextMeeting.id;
  const nextDetail = address + nextApi.slice('/api'.length);
  await leader.goto(nextDetail);
  await beginDraft(leader, '취소와 겹친 준비');
  await write(mobileLeader, nextApi + '/cancel', { expectedVersion: 1 }, 200);
  await button(leader, '준비 저장').click();
  await exact(leader, '회차가 취소되어 준비를 추가할 수 없어요.').waitFor();
  await exact(leader, '취소').waitFor();
  console.log('PASS #38 concurrent finalization and cancellation are displayed after a rejected preparation save');

  const last = await write(mobileLeader, meetings, { ...meetingBody, title: '접근과 계정 전환 검증' }, 201);
  const lastApi = address + meetings + '/' + last.id;
  const lastDetail = address + new URL(lastApi).pathname.slice('/api'.length);
  await leader.goto(lastDetail);
  await beginDraft(leader, '권한을 잃기 전 작성한 준비');
  const unavailable = { status: 404, json: { code: 'NOT_FOUND' } };
  await leader.route(lastApi, route => route.fulfill(unavailable), { times: 1 });
  await leader.route(lastApi + '/preparations', route => route.fulfill(unavailable), { times: 1 });
  await button(leader, '준비 저장').click();
  await heading(leader, '회차를 열 수 없어요').waitFor();
  assert.equal(await field(leader, '준비 제목').count(), 0);
  await leader.reload();
  await beginDraft(leader, '계정 전환 전 작성한 준비');
  await write(mobileLeader, '/api/logout', null, 204);
  await expire('session', 'a');
  await button(leader, '준비 저장').click();
  await leader.getByRole('alert').filter({ hasText: '로그인 시간이 만료됐어요' }).waitFor();
  await signIn(leader, 'c');
  await heading(leader, '회차를 열 수 없어요').waitFor();
  assert.equal(await field(leader, '준비 제목').count(), 0);
  assert.equal(await exact(leader, '계정 전환 전 작성한 준비').count(), 0);
  console.log('PASS #38 access-denied reload, expired session and same-tab account switch discard the prior draft');
}
