import assert from 'node:assert/strict';
import { resolve } from 'node:path';

const common = '발표 자료 검토';
const fixed = '질문 한 개 준비';
const leaderOnly = '회차 기록 정리';
const title = '오늘 준비 점검';
const privateMemo = '모바일에서 확인한 개인 메모';
const unsavedMemo = '계정 전환 전 작성 중인 개인 메모';
const byRole = (scope, role, name) => scope.getByRole(role, { name, exact: true });
const task = (tab, name) => byRole(tab, 'article', name);
const memo = card => byRole(card, 'textbox', '개인 메모');
const prep = (tab, name) => byRole(tab, 'region', '회차 준비').getByRole('listitem')
  .filter({ has: tab.getByText(name, { exact: true }) });
const nav = tab => byRole(tab, 'navigation', '주요 탐색');
async function goToday(tab) {
  await byRole(nav(tab), 'link', '오늘').click();
  if (tab.viewportSize().width <= 640) await byRole(tab, 'button', '내 준비').click();
}
const focused = target => target.evaluate(node => node === document.activeElement);
const refreshSession = tab => tab.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
const failure = { status: 503, json: { code: 'SERVER_ERROR' } };

async function tabTo(tab, target) {
  await target.waitFor();
  for (let stops = 0; stops < 90; stops++) {
    if (await focused(target)) return;
    await tab.keyboard.press('Tab');
  }
  assert.fail('Keyboard Tab did not reach ' + target);
}

async function press(tab, target, key = 'Enter') {
  await tabTo(tab, target);
  await tab.keyboard.press(key);
}

async function openPreparation(tab, card) {
  const toggle = card.locator('.preparation-toggle');
  if (await toggle.getAttribute('aria-expanded') === 'false') await press(tab, toggle);
  assert.equal(await toggle.getAttribute('aria-expanded'), 'true');
  await memo(card).waitFor();
}

async function expectFocus(tab, target) {
  await target.waitFor();
  await tab.waitForFunction(node => node === document.activeElement, await target.elementHandle());
}

async function submit(tab, target, method, status = 200) {
  const saved = tab.waitForResponse(response => response.request().method() === method
    && new URL(response.url()).pathname.startsWith('/api/today/tasks/'));
  await press(tab, target, method === 'PATCH' && await target.getAttribute('type') === 'checkbox' ? 'Space' : 'Enter');
  assert.equal((await saved).status(), status);
}

async function checkTime(card, expected) {
  await card.locator('time[datetime]').first().waitFor();
  const values = await card.locator('time[datetime]').evaluateAll(nodes => nodes.map(node => Date.parse(node.dateTime)));
  assert.ok(values.includes(Date.parse(expected)), 'Expected due time ' + expected);
}

async function checkNavigation(tab, mobile) {
  const box = await nav(tab).boundingBox();
  const { width, height } = tab.viewportSize();
  assert.ok(box);
  if (mobile) assert.ok(box.y >= height * 0.75 && box.width >= width * 0.8, 'Mobile bottom navigation');
  else assert.ok(box.x + box.width / 2 < width / 2, 'Desktop left navigation');
  assert.equal(await tab.evaluate(() => document.documentElement.scrollWidth), width);
}

export async function exerciseToday({ leader, member, team, address, oidc, output, page, signIn }) {
  const previousMemberUrl = member.url();
  const todayUrl = address + '/today';
  const todayApi = address + '/api/today';
  const todayPageApi = todayApi + '?pagedUnplanned=true';
  const teamApi = address + '/api' + new URL(team).pathname;
  const clock = async day => {
    const url = new URL('/browser-fixture/clock', oidc);
    url.searchParams.set('day', day);
    assert.equal((await fetch(url, { method: 'POST' })).status, 200);
  };
  const csrf = async tab => (await (await tab.request.get(address + '/api/csrf')).json()).token;
  const otherDevice = await page({ width: 1280, height: 800 });
  await otherDevice.goto(address + '/teams');
  await signIn(otherDevice, 'b');
  await byRole(otherDevice, 'heading', '내 팀').waitFor();
  await clock('today');
  try {
    await leader.bringToFront();
    let release;
    const gate = new Promise(resolve => { release = resolve; });
    await leader.route(todayPageApi, async route => { await gate; await route.fulfill(failure); }, { times: 1 });
    await goToday(leader);
    try {
      await leader.getByRole('status').filter({ hasText: /불러오/ }).waitFor();
      assert.equal(await task(leader, common).count(), 0);
    } finally {
      release();
    }
    const retry = byRole(leader, 'button', '오늘 다시 불러오기');
    await retry.waitFor();
    const loaded = leader.waitForResponse(response => response.url() === todayPageApi && response.ok());
    await press(leader, retry);
    const empty = await (await loaded).json();
    assert.deepEqual(empty.tasks, []);
    assert.deepEqual(empty.meetings, []);
    assert.equal(empty.timeZone, 'Asia/Seoul');
    await byRole(leader, 'heading', '내 준비').waitFor();
    await leader.getByText('오늘 예정된 일정이 없어요.', { exact: true }).waitFor();
    await leader.getByText('오늘 목록에 담긴 준비가 없어요.', { exact: true }).waitFor();
    await leader.locator(`main time[datetime="${empty.date}"]`).filter({ hasText: /서울 기준/ }).waitFor();
    await expectFocus(leader, byRole(leader, 'heading', '오늘'));
    assert.equal(await leader.getByRole('article').count(), 0);
    await checkNavigation(leader, false);
    await press(leader, byRole(nav(leader), 'link', '팀'));
    await byRole(leader, 'heading', '내 팀').waitFor();
    await leader.getByRole('link', { name: /데이터베이스 스터디/ }).click();

    const { members } = await (await leader.request.get(teamApi)).json();
    const memberId = members.find(person => person.displayName === '김가을').membershipId;
    const leaderId = members.find(person => person.displayName === '박여름').membershipId;
    const start = empty.date + 'T13:00:00+09:00';
    const fixedDue = empty.date + 'T17:00:00+09:00';
    const headers = { 'X-CSRF-TOKEN': await csrf(leader) };
    const created = await leader.request.post(teamApi + '/meetings', { headers, data: {
      title, startsAt: start, callUrl: null, preparations: [
        { title: common, dueKind: 'MEETING_START', fixedDueAt: null, assigneeMembershipId: null },
        { title: fixed, dueKind: 'FIXED', fixedDueAt: fixedDue, assigneeMembershipId: memberId },
        { title: leaderOnly, dueKind: 'MEETING_START', fixedDueAt: null, assigneeMembershipId: leaderId },
      ],
    } });
    assert.equal(created.status(), 201);
    let meeting = await created.json();
    const source = team + '/meetings/' + meeting.id;
    const sourceApi = teamApi + '/meetings/' + meeting.id;
    await goToday(leader);
    const meetingLink = leader.getByRole('link', { name: new RegExp(title) });
    assert.equal(await meetingLink.getAttribute('href'), new URL(source).pathname);
    await press(leader, meetingLink);
    await byRole(leader, 'heading', title).waitFor();
    assert.equal(leader.url(), source);
    assert.equal(await byRole(prep(leader, fixed), 'button', '내 오늘에 담기').count(), 0);
    await press(leader, byRole(prep(leader, common), 'button', '내 오늘에 담기'));
    const desktopTask = task(leader, common);
    await expectFocus(leader, desktopTask);
    await openPreparation(leader, desktopTask);
    await tabTo(leader, memo(desktopTask));
    await leader.keyboard.type('desktop note');
    // Snapshot the real GET before the PATCH commits, then deliver that old snapshot after the save.
    const allowPatch = Promise.withResolvers();
    const allowRead = Promise.withResolvers();
    const snapshot = Promise.withResolvers();
    const patchStarted = leader.waitForRequest(req => req.method() === 'PATCH' && req.url().startsWith(todayApi + '/tasks/'));
    await leader.route('**/api/today/tasks/*', async route => {
      await allowPatch.promise;
      await route.continue();
    }, { times: 1 });
    await leader.route(todayPageApi, async route => {
      const upstream = await route.fetch();
      snapshot.resolve(await upstream.json());
      await allowRead.promise;
      await route.fulfill({ response: upstream });
    }, { times: 1 });
    const saving = submit(leader, byRole(desktopTask, 'button', '메모 저장'), 'PATCH');
    try {
      await patchStarted;
      await refreshSession(leader);
      const stale = (await snapshot.promise).tasks.find(item => item.title === common);
      assert.equal(stale.memo, null);
      assert.equal(stale.version, 1);
      allowPatch.resolve();
      await saving;
      await leader.getByText('메모를 저장했어요.', { exact: true }).waitFor({ state: 'attached' });
    } finally {
      allowPatch.resolve();
      allowRead.resolve();
    }
    await desktopTask.waitFor();
    assert.equal(await memo(desktopTask).inputValue(), 'desktop note');
    await submit(leader, byRole(desktopTask, 'checkbox', '완료'), 'PATCH');
    console.log('PASS late pre-save GET preserves the committed memo and the version for the next edit');
    await leader.screenshot({ path: resolve(output, 'today-desktop.png') });
    await press(leader, byRole(desktopTask, 'link', '출처 회차 열기'));
    await byRole(leader, 'heading', title).waitFor();
    await leader.goBack();
    await desktopTask.waitFor();
    const desktopUrl = leader.url();
    await leader.reload();
    await desktopTask.waitFor();
    assert.equal(leader.url(), desktopUrl);
    await openPreparation(leader, desktopTask);
    assert.equal(await memo(desktopTask).inputValue(), 'desktop note');
    assert.equal(await byRole(desktopTask, 'checkbox', '완료').isChecked(), true);
    console.log('PASS today desktop keyboard capture, edit, completion, same-tab source/back/reload, empty and failed reads');

    await member.setViewportSize({ width: 360, height: 780 });
    await member.bringToFront();
    await member.goto(source);
    await byRole(member, 'button', '준비').click();
    const theirRow = prep(member, leaderOnly);
    await theirRow.getByText(/박여름/).waitFor();
    assert.equal(await byRole(theirRow, 'button', '내 오늘에 담기').count(), 0);
    await prep(member, fixed).getByText(/김가을/).waitFor();
    const commonPrep = prep(member, common);
    const captureStatuses = [];
    const captureEndpoint = '**/preparations/*/capture';
    await member.route(captureEndpoint, async route => {
      const result = await route.fetch();
      captureStatuses.push(result.status());
      if (captureStatuses.length === 1) await route.fulfill(failure);
      else await route.fulfill({ response: result });
    });
    await press(member, byRole(commonPrep, 'button', '내 오늘에 담기'));
    await commonPrep.getByRole('alert').waitFor();
    const retryCapture = byRole(commonPrep, 'button', '다시 담기');
    await expectFocus(member, retryCapture);
    await member.keyboard.press('Enter');
    const mobileTask = task(member, common);
    await expectFocus(member, mobileTask);
    await member.unroute(captureEndpoint);
    assert.deepEqual(captureStatuses, [201, 200]);
    await checkNavigation(member, true);
    await openPreparation(member, mobileTask);
    assert.equal(await memo(mobileTask).inputValue(), '');
    await checkTime(mobileTask, start);
    await member.evaluate(() => window.scrollTo(0, 0));
    await member.screenshot({ path: resolve(output, 'today-mobile.png') });
    await tabTo(member, memo(mobileTask));
    await member.keyboard.insertText(privateMemo);
    const writePath = '**/api/today/tasks/*';
    await member.route(writePath, route => route.fulfill(failure), { times: 1 });
    await submit(member, byRole(mobileTask, 'button', '메모 저장'), 'PATCH', 503);
    await mobileTask.getByRole('alert').waitFor();
    await expectFocus(member, memo(mobileTask));
    assert.equal(await memo(mobileTask).inputValue(), privateMemo);
    await submit(member, byRole(mobileTask, 'button', '메모 저장'), 'PATCH');
    await submit(member, byRole(mobileTask, 'checkbox', '완료'), 'PATCH');
    await press(member, byRole(mobileTask, 'link', '출처 회차 열기'));
    await byRole(member, 'heading', title).waitFor();
    await member.reload();
    await byRole(member, 'heading', title).waitFor();
    assert.equal(member.url(), source);
    await byRole(member, 'button', '준비').click();
    await press(member, byRole(prep(member, common), 'button', '내 오늘에 담기'));
    await expectFocus(member, mobileTask);
    await openPreparation(member, mobileTask);
    assert.equal(await memo(mobileTask).inputValue(), privateMemo);
    assert.equal(await byRole(mobileTask, 'checkbox', '완료').isChecked(), true);
    await submit(member, byRole(mobileTask, 'checkbox', '완료'), 'PATCH');
    await tabTo(member, memo(mobileTask));
    await member.keyboard.press('ControlOrMeta+a');
    await member.keyboard.press('Backspace');
    await submit(member, byRole(mobileTask, 'button', '메모 저장'), 'PATCH');
    await member.reload();
    await mobileTask.waitFor();
    await openPreparation(member, mobileTask);
    assert.equal(await memo(mobileTask).inputValue(), '');
    assert.equal(await byRole(mobileTask, 'checkbox', '완료').isChecked(), false);
    console.log('PASS 360px mobile keyboard capture with lost response, save retry focus, memo clear, checkbox and source');

    const mine = '충돌 후 내 입력을 다시 적용';
    const remote = '다른 기기에서 먼저 저장';
    const apply = byRole(mobileTask, 'button', '내 변경 다시 적용');
    async function saveFromOtherDevice(value) {
      const baseline = (await (await otherDevice.request.get(todayApi)).json()).tasks.find(item => item.title === common);
      const saved = await otherDevice.request.patch(todayApi + '/tasks/' + baseline.id, {
        headers: { 'X-CSRF-TOKEN': await csrf(otherDevice) }, data: { expectedVersion: baseline.version, memo: value },
      });
      assert.equal(saved.status(), 200);
    }
    await saveFromOtherDevice('다른 기기에서 작성한 초안');
    const completion = byRole(mobileTask, 'checkbox', '완료');
    await submit(member, completion, 'PATCH', 409);
    await expectFocus(member, apply);
    await submit(member, apply, 'PATCH');
    await expectFocus(member, completion);
    assert.equal(await completion.isChecked(), true);
    await submit(member, completion, 'PATCH');
    await memo(mobileTask).fill(mine);
    await saveFromOtherDevice(remote);
    await submit(member, byRole(mobileTask, 'button', '메모 저장'), 'PATCH', 409);
    await apply.waitFor();
    assert.ok((await mobileTask.innerText()).includes(remote));
    assert.equal(await memo(mobileTask).inputValue(), mine);
    await apply.evaluate(node => node.scrollIntoView({ block: 'center' }));
    await member.screenshot({ path: resolve(output, 'today-conflict-mobile.png') });
    await submit(member, apply, 'PATCH');
    await member.reload();
    await mobileTask.waitFor();
    await openPreparation(member, mobileTask);
    assert.equal(await memo(mobileTask).inputValue(), mine);
    await submit(member, byRole(mobileTask, 'checkbox', '완료'), 'PATCH');
    // An edited completed task can drop out of a plain Today list on a new Seoul date.
    await goToday(member);
    assert.equal(member.url(), todayUrl);
    const midnightDraft = '날짜가 바뀐 뒤 이어 쓰는 메모';
    await openPreparation(member, mobileTask);
    await memo(mobileTask).fill(midnightDraft);
    await member.route(writePath, route => route.fulfill(failure), { times: 1 });
    await submit(member, byRole(mobileTask, 'button', '메모 저장'), 'PATCH', 503);
    await mobileTask.getByRole('alert').waitFor();
    await clock('tomorrow');
    const onNewDay = member.waitForResponse(response => response.url() === todayPageApi && response.ok());
    await refreshSession(member);
    assert.deepEqual((await (await onNewDay).json()).tasks, []);
    await byRole(member, 'heading', '지난 완료').waitFor();
    assert.equal(await memo(mobileTask).inputValue(), midnightDraft);
    await submit(member, byRole(mobileTask, 'button', '메모 저장'), 'PATCH');
    console.log('PASS failed draft survives Seoul date change and same-tab session refresh outside the daily list');
    await member.goto(todayUrl);
    await byRole(member, 'button', '내 준비').click();
    await byRole(member, 'heading', '내 준비').waitFor();
    assert.equal(await mobileTask.count(), 0);
    await member.goto(source);
    await byRole(member, 'button', '준비').click();
    await press(member, byRole(prep(member, common), 'button', '내 오늘에 담기'));
    await expectFocus(member, mobileTask);
    await openPreparation(member, mobileTask);
    assert.equal(await memo(mobileTask).inputValue(), midnightDraft);
    assert.equal(await byRole(mobileTask, 'checkbox', '완료').isChecked(), true);
    await member.reload();
    await mobileTask.waitFor();
    await openPreparation(member, mobileTask);
    assert.equal(await memo(mobileTask).inputValue(), midnightDraft);
    await clock('today');
    await submit(member, byRole(mobileTask, 'checkbox', '완료'), 'PATCH');
    await expectFocus(member, byRole(mobileTask, 'checkbox', '완료'));
    await member.getByText('오늘 목록에 담긴 준비가 없어요.', { exact: true }).waitFor({ state: 'hidden' });
    console.log('PASS second-session conflict shows both values, explicit reapply, and prior-day completed capture reopening');

    await press(member, byRole(mobileTask, 'link', '출처 회차 열기'));
    await byRole(member, 'button', '준비').click();
    await press(member, byRole(prep(member, fixed), 'button', '내 오늘에 담기'));
    const fixedTask = task(member, fixed);
    await expectFocus(member, fixedTask);
    await checkTime(fixedTask, fixedDue);
    async function moveMeeting(startsAt) {
      const saved = await leader.request.put(sourceApi + '/schedule', {
        headers, data: { expectedVersion: meeting.version, startsAt, callUrl: null },
      });
      assert.equal(saved.status(), 200);
      meeting = await saved.json();
      await member.reload();
      await mobileTask.waitFor();
      await checkTime(fixedTask, fixedDue);
    }
    const later = empty.date + 'T14:00:00+09:00';
    await moveMeeting(later);
    await checkTime(mobileTask, later);
    await moveMeeting(null);
    await mobileTask.getByText(/기한 미정/).waitFor();
    await moveMeeting(later);
    const canceled = await leader.request.post(sourceApi + '/cancel', { headers, data: { expectedVersion: meeting.version } });
    assert.equal(canceled.status(), 200);
    await member.reload();
    await mobileTask.getByText(/기한 미정/).waitFor();
    await checkTime(fixedTask, fixedDue);
    assert.equal(await member.getByRole('link', { name: new RegExp(title) }).count(), 0);
    await member.goto(source);
    await byRole(member, 'heading', title).waitFor();
    assert.equal(await byRole(member, 'button', '내 오늘에 담기').count(), 0);
    console.log('PASS current meeting due, fixed due, unscheduled and canceled meeting state in browser');

    await member.setViewportSize({ width: 390, height: 844 });
    await member.goto(previousMemberUrl);
    await leader.goto(team);
    await byRole(leader, 'heading', '데이터베이스 스터디').waitFor();
    return {
      async checkRemoved(tab) {
        await goToday(tab);
        for (const name of [common, fixed]) {
          const card = task(tab, name);
          await card.waitFor();
          await openPreparation(tab, card);
          assert.equal(await byRole(card, 'link', '출처 회차 열기').count(), 0);
          assert.doesNotMatch(await card.innerText(), /기한/);
        }
        assert.equal(await memo(task(tab, common)).inputValue(), midnightDraft);
        assert.equal(await byRole(task(tab, common), 'checkbox', '완료').isChecked(), false);
        console.log('PASS revoked membership preserves personal content and removes both sources and deadlines');
      },
      async leaveDraft(tab) {
        await goToday(tab);
        await openPreparation(tab, task(tab, common));
        await memo(task(tab, common)).fill(unsavedMemo);
      },
      async checkAccountSwitch(tab) {
        await byRole(tab, 'heading', '정겨울님, 안녕하세요.').waitFor();
        await tab.waitForURL(todayUrl);
        await byRole(tab, 'button', '내 준비').click();
        await byRole(tab, 'heading', '내 준비').waitFor();
        assert.equal(await tab.getByRole('article').count(), 0);
        assert.ok(!(await tab.locator('body').innerText()).includes(midnightDraft));
        assert.ok(!(await tab.locator('textarea').evaluateAll(inputs => inputs.map(input => input.value))).includes(unsavedMemo));
        console.log('PASS expired Today session and same-browser account switch clear saved items and unsaved memo');
      },
    };
  } finally {
    await clock('reset');
    const loggedOut = await otherDevice.request.post(address + '/api/logout', {
      headers: { 'X-CSRF-TOKEN': await csrf(otherDevice) },
    });
    assert.equal(loggedOut.status(), 204);
    await otherDevice.close();
  }
}
