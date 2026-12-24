import assert from 'node:assert/strict';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });

export async function exerciseFriendTeamInvite({ leader, member, address, get, write, shot, friend, visibleRead, assertRead }) {
  const team = await write(leader, '/api/teams', 'POST', { name: '저녁 독서 모임' }, 201, true);
  const path = '/api/teams/' + team.id;
  const link = await write(leader, path + '/invitations', 'POST', undefined, 201);
  await leader.goto(address + '/teams/' + team.id);
  await button(leader, '친구 초대').click();
  const choose = button(leader, friend.displayName + ' 초대');
  await choose.waitFor();
  await shot(leader, 'team-friend-picker');
  await choose.click();
  const dialog = leader.getByRole('dialog', { name: '친구에게 초대장을 보낼까요?' });
  await dialog.getByText(/기존 QR 코드와 링크는 취소돼요/).waitFor();
  await button(dialog, '돌아가기').click();
  assert.equal((await get(leader, path)).activeInvitationId, link.id);
  await choose.click();
  await button(dialog, '초대장 보내기').click();
  await leader.getByRole('status').filter({ hasText: '팀 초대장을 보냈어요' }).waitFor();
  const pending = await get(leader, path);
  assert.notEqual(pending.activeInvitationId, link.id);
  assert.equal(pending.invitedFriendshipId, friend.id);
  const alert = (await get(member, '/api/interactions')).items.find(i => i.eventId === pending.activeInvitationId);
  assert.equal(alert?.kind, 'FRIEND');
  assert.equal(alert.unread, true);
  await member.goto(address + '/inbox');
  const read = visibleRead();
  await button(member, '친구 채팅 열기').click();
  await assertRead(read, 'FRIEND');
  const card = member.locator('.chat-invitation').filter({ hasText: team.name });
  await card.waitFor();
  await shot(member, 'team-friend-card');
  await button(card, '초대 수락').click();
  await card.getByRole('link', { name: '참여한 팀 열기' }).click();
  await member.getByRole('heading', { name: team.name, exact: true }).waitFor();
  const joined = await get(member, path);
  assert.equal(joined.team.role, 'MEMBER');
  assert.equal(joined.members.length, 2);
  await leader.reload();
  await button(leader, '친구 초대').click();
  await leader.locator('.friend-picker').getByText('참여 중', { exact: true }).waitFor();
  assert.equal(await choose.count(), 0);
  console.log('PASS team invite replacement, friend inbox unread/read, recipient card acceptance and member exclusion');
}
