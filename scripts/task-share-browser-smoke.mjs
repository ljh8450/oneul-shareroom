import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const label = (scope, name) => scope.getByLabel(name, { exact: true });
const dialog = (scope, name) => scope.getByRole('dialog', { name, exact: true });
const sharesRegion = scope => scope.getByRole('region', { name: '공유된 할 일', exact: true });

export async function exerciseTaskSharing({ page, signIn, address, output }) {
  const [owner, member] = await Promise.all(['repeat-a', 'repeat-c'].map(async (fixture, index) => {
    const tab = await page(index ? { width: 390, height: 844 } : { width: 1440, height: 900 });
    await tab.goto(address + '/teams');
    await signIn(tab, fixture);
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    const account = await (await tab.request.get(address + '/api/me')).json();
    return { tab, token, account };
  }));

  async function write(actor, path, method, data, expected, keyed = false) {
    const headers = { 'X-CSRF-TOKEN': actor.token };
    if (keyed) headers['Idempotency-Key'] = randomUUID();
    const response = await actor.tab.request.fetch(address + path, { method, data, headers });
    assert.equal(response.status(), expected, `${method} ${path}`);
    return expected === 204 ? null : response.json();
  }

  const team = await write(owner, '/api/teams', 'POST', { name: '할 일 공유 검증 팀' }, 201, true);
  const teamApi = '/api/teams/' + team.id;
  const invite = await write(owner, teamApi + '/invitations', 'POST', undefined, 201);
  const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
  await write(member, '/api/invitations/accept', 'POST', { token }, 200);
  const meeting = await write(owner, teamApi + '/meetings', 'POST', {
    title: '공유 확인 회차', startsAt: null, callUrl: null, preparations: [],
  }, 201);
  const meetingApi = teamApi + '/meetings/' + meeting.id;
  const meetingUrl = address + meetingApi.slice(4);
  const shareApi = meetingApi + '/shared-tasks';
  const taskTitle = '발표 전에 읽을 원문';
  const note = '내 브라우저에서만 볼 메모';
  const task = await write(owner, '/api/planner/tasks', 'POST', {
    title: taskTitle, plannedDate: null, dueAt: '2030-06-13T18:00:00+09:00', memo: note,
  }, 201, true);

  async function review(tab, id, title, includeDue) {
    await tab.goto(address + '/today#task-' + id);
    await button(tab, title + ' 공유').click();
    const editor = dialog(tab, '할 일 공유');
    await label(editor, '공유할 팀').selectOption(team.id);
    await label(editor, '공유할 회차').selectOption(meeting.id);
    if (includeDue) {
      const due = label(editor, '기한도 공유');
      await due.check();
      await label(editor, '공유할 회차').selectOption('');
      assert.ok(!await due.isChecked());
      assert.ok(await due.isDisabled());
      await label(editor, '공유할 회차').selectOption(meeting.id);
      assert.ok(!await due.isChecked());
      await due.check();
    }
    await button(editor, '공개 내용 미리 보기').click();
    const reviewed = dialog(tab, '공유 내용 확인');
    await reviewed.getByText(title, { exact: true }).waitFor();
    assert.equal(await reviewed.getByText(note, { exact: true }).count(), 0);
    await reviewed.getByText(/개인 메모와 완료 상태는 공개하지/).waitFor();
    return reviewed;
  }

  const preview = await review(owner.tab, task.id, taskTitle, true);
  await preview.getByText(/공개 기한/).waitFor();
  await owner.tab.screenshot({ path: resolve(output, '44-share-preview-desktop.png') });
  let key;
  await owner.tab.route(address + shareApi, async route => {
    key = route.request().headers()['idempotency-key'];
    assert.equal((await route.fetch()).status(), 201);
    await route.fulfill({ status: 502, json: { code: 'SERVER_ERROR' } });
  }, { times: 1 });
  await button(preview, '공유 확정').click();
  await preview.getByRole('alert').waitFor();
  const retry = owner.tab.waitForResponse(response => response.url() === address + shareApi && response.request().method() === 'POST');
  await button(preview, '공유 확정').click();
  const recovered = await retry;
  assert.equal(recovered.status(), 200);
  assert.ok(key);
  assert.equal(recovered.request().headers()['idempotency-key'], key);
  const publicTask = await recovered.json();
  assert.deepEqual(Object.keys(publicTask).sort(), ['dueAt', 'id', 'sharedAt', 'sharedByMembershipId', 'title']);
  await button(dialog(owner.tab, '할 일 공유 완료'), '닫기').click();
  const withoutDue = await review(owner.tab, task.id, taskTitle, false);
  await withoutDue.getByText('기한 공개 안 함', { exact: true }).waitFor();
  await button(withoutDue, '공유 확정').click();
  await withoutDue.getByRole('alert').filter({ hasText: '기존 공개본을 철회' }).waitFor();
  assert.equal(await button(withoutDue, '공유 확정').isDisabled(), true);
  await withoutDue.getByRole('link', { name: '기존 공개본 열기' }).click();
  await member.tab.goto(meetingUrl);
  const panel = sharesRegion(member.tab);
  await panel.getByText(taskTitle, { exact: true }).waitFor();
  assert.equal(await panel.getByRole('listitem').count(), 1);
  assert.equal(await panel.getByRole('listitem').locator('time').getAttribute('datetime'), publicTask.dueAt);
  assert.equal(await panel.getByText(note, { exact: true }).count(), 0);
  await panel.scrollIntoViewIfNeeded();
  await member.tab.screenshot({ path: resolve(output, '44-shared-task-mobile.png') });

  const privatePath = '/api/planner/tasks/' + task.id;
  await write(owner, privatePath, 'PUT', {
    title: '공개하지 않은 새 제목', plannedDate: null, dueAt: null, memo: note, isCompleted: true, expectedVersion: task.version,
  }, 200);
  await member.tab.reload();
  await panel.getByText(taskTitle, { exact: true }).waitFor();
  assert.equal(await panel.getByText('공개하지 않은 새 제목', { exact: true }).count(), 0);
  const before = await (await owner.tab.request.get(address + teamApi)).json();
  const idOf = actor => before.members.find(m => m.accountId === actor.account.id).membershipId;
  const transfer = teamApi + '/leadership/transfer';
  await write(owner, transfer, 'POST', { membershipId: idOf(member) }, 200, true);
  await member.tab.reload();
  await panel.getByText(taskTitle, { exact: true }).waitFor();
  assert.equal(await button(panel, taskTitle + ' 공유 철회').count(), 0);
  assert.equal((await member.tab.request.get(address + privatePath)).status(), 404);
  await write(member, shareApi + '/' + publicTask.id, 'DELETE', undefined, 403);
  assert.deepEqual(await (await member.tab.request.get(address + shareApi + '/' + publicTask.id)).json(), publicTask);
  await owner.tab.reload();
  await button(sharesRegion(owner.tab), taskTitle + ' 공유 철회').click();
  await button(dialog(owner.tab, '할 일 공유를 철회할까요?'), '공유 철회 확정').click();
  await owner.tab.getByText('할 일 공유를 철회했어요.', { exact: true }).waitFor();
  assert.equal((await member.tab.request.get(address + shareApi + '/' + publicTask.id)).status(), 404);
  assert.equal((await (await owner.tab.request.get(address + privatePath)).json()).memo, note);

  // Return to the already open meeting before doing a full navigation.
  await member.tab.bringToFront();
  await member.tab.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  const empty = panel.getByText('공유된 할 일이 없어요.', { exact: true });
  await empty.waitFor();
  assert.equal(await panel.getByText(taskTitle, { exact: true }).count(), 0);
  assert.equal(await panel.locator('time').count(), 0);
  await member.tab.reload();
  await empty.waitFor();
  await panel.screenshot({ path: resolve(output, '154-withdrawn.png') });
  await write(member, transfer, 'POST', { membershipId: idOf(owner) }, 200, true);
  console.log('PASS new leader denied private original and withdrawal, former leader withdrew own snapshot');

  const phoneTask = await write(member, '/api/planner/tasks', 'POST', {
    title: '모바일에서 고른 준비', plannedDate: null, dueAt: null, memo: '폰의 비공개 메모',
  }, 201, true);
  const phonePreview = await review(member.tab, phoneTask.id, phoneTask.title, false);
  await phonePreview.getByText('기한 공개 안 함', { exact: true }).waitFor();
  await button(phonePreview, '공유 확정').click();
  await dialog(member.tab, '할 일 공유 완료').getByRole('link', { name: '공유한 회차 열기' }).click();
  await panel.getByText(phoneTask.title, { exact: true }).waitFor();
  const details = await (await owner.tab.request.get(address + teamApi)).json();
  const memberId = details.members.find(item => item.accountId === member.account.id).membershipId;
  await write(owner, teamApi + '/members/' + memberId, 'DELETE', undefined, 204);
  await member.tab.reload();
  await member.tab.getByRole('heading', { name: '회차를 열 수 없어요', exact: true }).waitFor();
  assert.equal(await panel.count(), 0);
  assert.equal((await member.tab.request.get(address + shareApi)).status(), 404);
  await owner.tab.reload();
  await sharesRegion(owner.tab).getByText('공유된 할 일이 없어요.', { exact: true }).waitFor();
  console.log('PASS AT-19 task share preview, lost response recovery, snapshot privacy, withdrawal and access revocation');
}
