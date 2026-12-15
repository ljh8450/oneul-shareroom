import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

export async function exerciseDataRequests({ page, signIn, address, output }) {
  const owner = await page({ width: 390, height: 844 });
  const next = await page({ width: 1440, height: 900 });
  await Promise.all([owner.goto(address + '/teams'), next.goto(address + '/teams')]);
  await Promise.all([signIn(owner, 'repeat-e'), signIn(next, 'repeat-f')]);
  await Promise.all([owner, next].map(tab => tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor()));

  async function write(tab, path, method, status, data) {
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    const response = await tab.request.fetch(address + path, { method, data, headers: {
      'X-CSRF-TOKEN': token, 'Idempotency-Key': randomUUID(),
    } });
    assert.equal(response.status(), status, method + ' ' + path);
    return response.json();
  }

  const team = await write(owner, '/api/teams', 'POST', 201, { name: '데이터 검증 팀' });
  const path = '/api/teams/' + team.id;
  const invitation = await write(owner, path + '/invitations', 'POST', 201);
  const token = new URLSearchParams(new URL(invitation.inviteUrl).hash.slice(1)).get('token');
  await write(next, '/api/invitations/accept', 'POST', 200, { token });
  const nextAccount = await (await next.request.get(address + '/api/me')).json();
  const teamDetail = await (await owner.request.get(address + path)).json();
  const nextMembership = teamDetail.members.find(item => item.accountId === nextAccount.id).membershipId;

  await owner.getByRole('link', { name: '프로필 설정', exact: true }).click();
  const panel = owner.getByRole('region', { name: '내 데이터', exact: true });
  await panel.getByRole('button', { name: '내보내기 요청' }).click();
  const download = owner.waitForEvent('download');
  await panel.getByRole('link', { name: 'ZIP 다운로드' }).click();
  assert.equal((await download).suggestedFilename(), 'shareroom-data.zip');
  await panel.getByRole('button', { name: '다운로드 회수' }).click();
  await panel.getByText('내보내기 · 다운로드 회수', { exact: true }).waitFor();
  await panel.getByRole('button', { name: '계정 삭제 요청' }).click();
  await panel.getByRole('link', { name: '데이터 검증 팀 설정 열기' }).waitFor();
  await panel.getByText('계정 삭제 · 팀장 위임 필요', { exact: true }).waitFor();
  assert.equal(await owner.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
  await panel.getByText('계정 삭제 · 팀장 위임 필요', { exact: true })
    .evaluate(node => node.scrollIntoView({ block: 'center' }));
  await owner.screenshot({ path: resolve(output, '53-leadership-block-mobile.png') });
  await write(owner, path + '/leadership/transfer', 'POST', 200, { membershipId: nextMembership });
  await panel.getByRole('button', { name: '요청 상태 새로고침' }).click();
  await panel.getByRole('button', { name: '삭제 확인', exact: true }).click();
  const dialog = owner.getByRole('dialog', { name: '계정을 삭제할까요?' });
  await dialog.getByRole('button', { name: '돌아가기', exact: true }).click();
  await panel.getByRole('button', { name: '삭제 확인', exact: true }).click();
  await dialog.getByRole('button', { name: '계정 영구 삭제' }).click();
  await owner.getByRole('status').filter({ hasText: '계정을 삭제했어요.' }).waitFor();
  assert.equal((await owner.request.get(address + '/api/me')).status(), 401);
  assert.equal((await next.request.get(address + path)).status(), 200);
  await owner.screenshot({ path: resolve(output, '53-account-deleted-mobile.png') });
  await Promise.all([owner.close(), next.close()]);
  console.log('PASS own ZIP download, revocation, mobile leader prerequisite and confirmed deletion');
}
