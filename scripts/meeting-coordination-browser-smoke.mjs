import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const field = (scope, name) => scope.getByLabel(name, { exact: true });
const region = (scope, name) => scope.getByRole('region', { name, exact: true });
const status = (scope, message) => scope.getByRole('status').filter({ hasText: message });

export async function exerciseMeetingCoordination({ page, signIn, address, output }) {
  const [leader, member] = await Promise.all(['repeat-a', 'repeat-c'].map(async (account, index) => {
    const tab = await page(index ? { width: 390, height: 844 } : { width: 1440, height: 900 });
    await tab.goto(address + '/teams');
    await signIn(tab, account);
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    return tab;
  }));

  async function write(tab, path, method, data, expected, keyed = false) {
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    const headers = { 'X-CSRF-TOKEN': token };
    if (keyed) headers['Idempotency-Key'] = randomUUID();
    const response = await tab.request.fetch(address + path, { method, data, headers });
    assert.equal(response.status(), expected, method + ' ' + path);
    return expected === 204 ? null : response.json();
  }

  const team = await write(leader, '/api/teams', 'POST', { name: '회차 조율 브라우저 검증' }, 201, true);
  const teamPath = '/api/teams/' + team.id;
  const invite = await write(leader, teamPath + '/invitations', 'POST', undefined, 201);
  const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
  await write(member, '/api/invitations/accept', 'POST', { token }, 200);
  const roster = await (await leader.request.get(address + teamPath)).json();
  const participant = roster.members.find(person => person.role === 'MEMBER');
  const preparation = { title: '원문 검토', assigneeMembershipId: null, dueKind: 'MEETING_START', fixedDueAt: null };
  const meeting = await write(leader, teamPath + '/meetings', 'POST', {
    title: '조율할 회차', startsAt: null, callUrl: null, preparations: [preparation],
  }, 201);
  const path = teamPath + '/meetings/' + meeting.id;
  const detail = address + path.slice('/api'.length);
  const prep = (await (await leader.request.get(address + path)).json()).preparations[0];
  const prepPath = path + '/preparations/' + prep.id;
  const template = await write(leader, path + '/materials', 'POST',
    { title: '스터디 양식', kind: 'TEMPLATE', url: 'https://example.org/template' }, 201, true);
  const day = new Date(Date.now() + 4 * 86_400_000).toISOString().slice(0, 10);
  const first = day + 'T20:00';
  const second = day + 'T21:00';
  await member.goto(detail);
  await button(member, '내 가능 시각 편집').click();
  await field(member, '후보 1 (서울 기준)').fill(first);
  await button(member, '가능 시각 저장').click();
  await status(member, '가능 시각을 저장했어요.').waitFor();
  await button(member, '내 가능 시각 편집').click();
  await field(member, '후보 1 (서울 기준)').fill(second);
  await button(member, '가능 시각 저장').click();
  await status(member, '가능 시각을 저장했어요.').waitFor();
  await member.screenshot({ path: resolve(output, '45-availability-mobile.png'), fullPage: true });

  await leader.goto(detail);
  await button(leader, second.replace('T', ' ') + ' 후보로 일정 편집').click();
  assert.equal(await field(leader, '시작 시각 (서울 기준)').inputValue(), second);
  await button(leader, '일정 저장').click();
  await status(leader, '회차 일정을 저장했어요.').waitFor();
  const attendance = region(leader, '참석 기록');
  await field(attendance, participant.displayName).selectOption('ABSENT');
  await button(attendance, '임시 저장').click();
  await status(attendance, '참석 기록을 임시 저장했어요.').waitFor();
  await button(attendance, '참석 확정').click();
  await status(attendance, '참석 기록을 확정했어요.').waitFor();
  await member.reload();
  await region(member, '참석 기록').getByText('내 참석 상태 · 불참', { exact: true }).waitFor();

  await button(leader, '원문 검토 준비 편집').click();
  await field(leader, '담당자').selectOption(participant.membershipId);
  await write(leader, prepPath, 'PUT', { ...preparation, expectedVersion: 1, dueKind: 'FIXED',
    fixedDueAt: day + 'T09:00:00Z' }, 200);
  await button(leader, '수정 저장').click();
  await button(leader, '최신 준비 열기').click();
  await field(leader, '담당자').selectOption(participant.membershipId);
  await button(leader, '수정 저장').click();
  await status(leader, '준비를 수정했어요.').waitFor();
  await member.reload();
  await button(member, '내 오늘에 담기').click();
  await member.waitForURL(url => url.pathname === '/today' && url.hash.startsWith('#task-'));
  await button(leader, '원문 검토 준비 철회').click();
  await button(leader.getByRole('dialog'), '준비 철회').click();
  await status(leader, '준비를 철회했어요.').waitFor();
  await member.goto(detail);
  await region(member, '회차 준비').getByText('등록된 준비가 없어요.').waitFor();

  const minutes = region(leader, '회의록');
  await button(minutes, '회의록 초안 작성').click();
  await field(minutes, '참고할 팀 양식').selectOption(template.id);
  await field(minutes, '작성 메모 · 팀장만').fill('게시 전 개인 메모');
  await field(minutes, '결정 사항').fill('지난 발표를 다음 주에 검토한다.');
  await field(minutes, '회의록 담당자').selectOption(participant.membershipId);
  await field(minutes, '회의록에 적을 기한 (서울 기준)').fill(first);
  await field(minutes, '회의록에 적을 다음 시각 (서울 기준)').fill(second);
  await button(minutes, '초안 저장').click();
  await status(minutes, '팀장에게만 보이는 초안을 저장했어요.').waitFor();
  await member.reload();
  await region(member, '회의록').getByText('게시된 회의록이 없어요.').waitFor();

  await write(leader, path + '/finalize', 'POST', {
    expectedVersion: 2, summary: '다음 주에 리뷰하기로 했다.',
    nextMeeting: { title: '다음 회차', startsAt: null, callUrl: null, preparations: [], materialIds: [] },
  }, 201, true);
  await leader.reload();
  await button(minutes, '팀에 회의록 게시').waitFor();
  const minutesApi = address + path + '/minutes';
  const requests = [];
  await leader.route(minutesApi, async route => {
    assert.equal(route.request().method(), 'POST');
    assert.equal((await route.fetch()).status(), 201);
    await route.abort('failed');
  }, { times: 1 });
  leader.on('request', request => {
    if (request.url() === minutesApi && request.method() === 'POST') requests.push(request.headers()['idempotency-key']);
  });
  await button(minutes, '팀에 회의록 게시').click();
  await minutes.getByRole('alert').waitFor();
  const retry = leader.waitForResponse(response => response.url() === minutesApi && response.status() === 200);
  await button(minutes, '팀에 회의록 게시').click();
  await retry;
  await status(minutes, '팀 회의록을 게시했어요.').waitFor();
  assert.equal(requests.length, 2);
  assert.equal(requests[0], requests[1]);
  await member.reload();
  const published = region(member, '회의록');
  await published.getByText('지난 발표를 다음 주에 검토한다.', { exact: true }).waitFor();
  assert.equal(await published.getByText('게시 전 개인 메모').count(), 0);
  assert.equal(await button(published, '회의록 초안 편집').count(), 0);
  await member.screenshot({ path: resolve(output, '45-published-minutes-mobile.png'), fullPage: true });
  await leader.screenshot({ path: resolve(output, '45-confirmed-attendance-desktop.png'), fullPage: true });
}
