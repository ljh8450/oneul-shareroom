import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const heading = (tab, name) => tab.getByRole('heading', { name, exact: true });
const button = (tab, name) => tab.getByRole('button', { name, exact: true });

export async function exerciseSettings({ page, signIn, address, output }) {
  const [leader, member, removed] = await Promise.all(['a', 'b', 'c'].map(async (id, index) => {
    const tab = await page(index === 0 ? { width: 1440, height: 900 } : { width: 390, height: 844 });
    await tab.goto(address + '/teams');
    await signIn(tab, 'repeat-' + id);
    await heading(tab, '내 팀').waitFor();
    const account = await (await tab.request.get(address + '/api/me')).json();
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    return { tab, account, token };
  }));

  async function write(actor, path, method, data, expected, keyed = false) {
    const headers = { 'X-CSRF-TOKEN': actor.token };
    if (keyed) headers['Idempotency-Key'] = randomUUID();
    const response = await actor.tab.request.fetch(address + path, { method, data, headers });
    assert.equal(response.status(), expected, `${method} ${path}`);
    if (expected !== 204) return response.json();
  }

  const team = await write(leader, '/api/teams', 'POST', { name: '개인 계획 검증 팀' }, 201, true);
  const teamPath = '/teams/' + team.id;
  const teamApi = '/api' + teamPath;
  for (const actor of [member, removed]) {
    const invite = await write(leader, teamApi + '/invitations', 'POST', undefined, 201);
    const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
    await write(actor, '/api/invitations/accept', 'POST', { token }, 200);
  }
  const meeting = await write(leader, teamApi + '/meetings', 'POST', {
    title: '프로필 변경 전 회차', startsAt: null, callUrl: null, preparations: [],
  }, 201);
  const meetingPath = teamPath + '/meetings/' + meeting.id;
  await write(member, '/api' + meetingPath + '/materials', 'POST', {
    title: '이름을 바꾸기 전에 등록한 자료', kind: 'REFERENCE', url: 'https://study.example.test/profile',
  }, 201, true);

  await member.tab.goto(address + teamPath);
  await member.tab.getByRole('link', { name: '프로필 설정', exact: true }).click();
  await member.tab.getByLabel('표시 이름', { exact: true }).fill('새 표시 이름');
  await button(member.tab, '표시 이름 저장').click();
  await member.tab.getByText('표시 이름을 저장했어요.', { exact: true }).waitFor();
  await heading(member.tab, '새 표시 이름님, 안녕하세요.').waitFor();
  await member.tab.screenshot({ path: resolve(output, '41-profile-mobile.png') });

  await leader.tab.goto(address + meetingPath);
  await leader.tab.getByText('작성자 · 새 표시 이름', { exact: true }).waitFor();
  await leader.tab.goto(address + teamPath);
  await button(leader.tab, '멤버 바로가기').click();
  const members = leader.tab.getByRole('region', { name: '팀 멤버' });
  await members.getByText('새 표시 이름', { exact: true }).waitFor();
  await button(leader.tab, '설정 바로가기').click();
  await button(leader.tab, '팀 설정 바로가기').click();
  await leader.tab.getByLabel('팀 이름', { exact: true }).fill('이름이 바뀐 검증 팀');
  await button(leader.tab, '팀 이름 저장').click();
  await heading(leader.tab, '이름이 바뀐 검증 팀').waitFor();

  const detail = await (await leader.tab.request.get(address + teamApi)).json();
  const removedId = detail.members.find(entry => entry.accountId === removed.account.id).membershipId;
  const memberId = detail.members.find(entry => entry.accountId === member.account.id).membershipId;
  const transfer = leader.tab.getByRole('dialog', { name: '팀장을 위임할까요?' });
  const select = leader.tab.getByLabel('다음 팀장', { exact: true });
  await select.selectOption(removedId);
  await button(leader.tab, '위임 내용 확인').click();
  await transfer.waitFor();
  await write(leader, teamApi + '/members/' + removedId, 'DELETE', undefined, 204);
  await button(transfer, '팀장 위임 확정').click();
  await transfer.waitFor({ state: 'hidden' });
  await leader.tab.getByRole('alert').filter({ hasText: '최신 멤버 목록' }).waitFor();
  assert.equal(await select.locator('option[value="' + removedId + '"]').count(), 0);

  await select.selectOption(memberId);
  await button(leader.tab, '위임 내용 확인').click();
  await transfer.getByText('새 표시 이름 님에게 위임합니다.', { exact: true }).waitFor();
  await button(transfer, '돌아가기').click();
  await transfer.waitFor({ state: 'hidden' });
  await button(leader.tab, '위임 내용 확인').click();
  await transfer.waitFor();
  await leader.tab.screenshot({ path: resolve(output, '41-transfer-confirmation-desktop.png') });

  const keys = [];
  await leader.tab.route(address + teamApi + '/leadership/transfer', async route => {
    keys.push(route.request().headers()['idempotency-key']);
    if (keys.length > 1) return route.continue();
    const upstream = await route.fetch();
    assert.equal(upstream.status(), 200);
    await route.fulfill({ status: 502, json: { code: 'SERVER_ERROR' } });
  });
  await button(transfer, '팀장 위임 확정').click();
  await transfer.getByRole('alert').waitFor();
  await button(transfer, '팀장 위임 확정').click();
  await leader.tab.getByText('팀장 위임을 완료했어요.', { exact: true }).waitFor();
  assert.equal(keys.length, 2);
  assert.ok(keys[0]);
  assert.equal(keys[1], keys[0]);
  assert.equal(await heading(leader.tab, '팀 설정').count(), 0);
  assert.equal(await heading(leader.tab, '초대 링크').count(), 0);

  await member.tab.goto(address + teamPath);
  await heading(member.tab, '이름이 바뀐 검증 팀').waitFor();
  await button(member.tab, '설정').click();
  await button(member.tab, '팀 설정').click();
  await heading(member.tab, '팀 설정').waitFor();
  await button(member.tab, '멤버').click();
  await button(member.tab, '초대').click();
  await button(member.tab, '초대 링크 발급 · QR 보기').click();
  await member.tab.getByLabel('공유할 초대 링크', { exact: true }).waitFor();
  await button(member.tab, '설정').click();
  await button(member.tab, '팀 설정').click();
  await heading(member.tab, '팀 설정').scrollIntoViewIfNeeded();
  await member.tab.screenshot({ path: resolve(output, '41-new-leader-mobile.png') });
  console.log('PASS AT-15 profile, material attribution, team rename, stale selection and transfer recovery in desktop/mobile Chrome');
}
