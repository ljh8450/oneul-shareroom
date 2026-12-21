import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

export async function exerciseTeamNoticePolicy({ page, signIn, address, oidc, output }) {
  const [leader, member] = await Promise.all(['repeat-e', 'repeat-f'].map(async (account, index) => {
    const tab = await page(index ? { width: 390, height: 844 } : { width: 1280, height: 900 });
    await tab.goto(address + '/teams');
    await signIn(tab, account);
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    return tab;
  }));
  async function write(tab, path, method, data, expected) {
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    const response = await tab.request.fetch(address + path, {
      method, data, headers: { 'X-CSRF-TOKEN': token, 'Idempotency-Key': randomUUID() },
    });
    assert.equal(response.status(), expected, method + ' ' + path);
    return expected === 204 ? null : response.json();
  }
  const team = await write(leader, '/api/teams', 'POST', { name: '자동 안내 스터디' }, 201);
  const base = '/api/teams/' + team.id;
  const invite = await write(leader, base + '/invitations', 'POST', undefined, 201);
  await write(member, '/api/invitations/accept', 'POST', {
    token: new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token'),
  }, 200);
  const all = { sendScheduleChanges: true, includeRolePreparationInReminder: true, notifyAssigneesAfterCloseout: true };
  await write(member, base + '/notice-policy', 'PUT', all, 403);
  assert.equal((await member.request.get(address + base + '/notice-policy')).status(), 403);
  const settings = address + '/teams/' + team.id + '#team-reminders';
  await leader.goto(settings);
  const policy = leader.getByRole('form', { name: '팀 안내 정책' });
  await policy.getByLabel('적용 범위').selectOption('MEMBER');
  const labels = ['확정 일정 변경·취소', '시작 10분 전 역할별 준비', '회의 뒤 담당 지정'];
  for (const label of labels) await policy.getByLabel(label, { exact: true }).check();
  await policy.getByRole('button', { name: '팀 정책 저장' }).click();
  await leader.getByText('팀 안내 정책을 저장했어요.').waitFor();
  await member.goto(settings);
  const mine = member.getByRole('form', { name: '내 자동 안내' });
  await mine.getByText('팀 적용 범위 · 멤버만').waitFor();
  assert.equal(await member.getByRole('form', { name: '팀 안내 정책' }).count(), 0);
  for (const label of labels) await mine.getByLabel(label, { exact: true }).check();
  await mine.getByRole('button', { name: '내 수신 설정 저장' }).click();
  await member.getByText('내 수신 설정을 저장했어요.').waitFor();
  assert.equal(await mine.getByText('· 수신 중', { exact: true }).count(), 3);
  await mine.screenshot({ path: resolve(output, '56-member-settings.png') });

  const meeting = await write(leader, base + '/meetings', 'POST', {
    title: '다음 주 스터디', startsAt: null, callUrl: null, preparations: [],
  }, 201);
  const path = base + '/meetings/' + meeting.id;
  const changed = await write(leader, path + '/schedule', 'PUT', {
    expectedVersion: meeting.version, startsAt: '2090-06-20T11:00:00+09:00', callUrl: null,
  }, 200);
  async function publish() {
    const response = await fetch(new URL('/browser-fixture/team-notices', oidc), { method: 'POST' });
    assert.equal(response.status, 200);
  }
  await publish();
  await member.goto(address + '/inbox');
  const notice = member.getByRole('listitem').filter({ hasText: '회차 일정이 변경됐어요' });
  await notice.getByText(/2090-06-20 11:00/).waitFor();
  await notice.getByRole('button', { name: '회차 열기' }).click();
  await member.waitForURL(address + path.slice(4));
  const reminders = member.getByRole('region', { name: '회차 알림' });
  await reminders.getByText('2090-06-20 10:50 서울').waitFor();
  await reminders.getByRole('button', { name: '회차 알림 켜기' }).click();
  await reminders.getByRole('button', { name: '회차 알림 끄기' }).waitFor();
  assert.equal((await (await member.request.get(address + path)).json()).reminderEnabled, true);
  await member.screenshot({ path: resolve(output, '56-meeting-reminder.png') });
  await reminders.getByRole('link', { name: '팀 자동 안내' }).click();
  await member.waitForURL(settings);
  await mine.getByText(/현재 받는 안내 3개/).waitFor();
  await write(leader, path + '/cancel', 'POST', { expectedVersion: changed.version }, 200);
  await publish();
  await publish();
  await member.goto(address + '/inbox');
  const canceled = member.getByRole('listitem').filter({ hasText: '회차 일정이 취소됐어요' });
  await canceled.waitFor();
  assert.equal(await canceled.count(), 1);
  assert.equal(await notice.count(), 0);
  await member.screenshot({ path: resolve(output, '56-canceled-inbox.png') });
  await member.goto(settings);
  await mine.getByLabel(labels[0], { exact: true }).uncheck();
  await mine.getByRole('button', { name: '내 수신 설정 저장' }).click();
  await member.getByText('내 수신 설정을 저장했어요.').waitFor();
  await member.goto(address + '/inbox');
  await member.getByText('아직 받은 알림이 없어요').waitFor();
  assert.equal(await canceled.count(), 0);
  console.log('PASS leader policy, member scope and consent, latest schedule/cancellation in inbox, withdrawal');
  await member.close();
  await leader.close();
}
