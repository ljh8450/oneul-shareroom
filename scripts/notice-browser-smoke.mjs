import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const field = (scope, name) => scope.getByLabel(name, { exact: true });
const section = (scope, name) => scope.getByRole('region', { name, exact: true });
const status = (scope, message) => scope.getByRole('status').filter({ hasText: message });

export async function exerciseNotices({ page, signIn, address, output }) {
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

  const team = await write(leader, '/api/teams', 'POST', { name: '공지 인수 검증 팀' }, 201, true);
  const teamPath = '/api/teams/' + team.id;
  const invite = await write(leader, teamPath + '/invitations', 'POST', undefined, 201);
  const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
  await write(member, '/api/invitations/accept', 'POST', { token }, 200);
  const roster = await (await leader.request.get(address + teamPath)).json();
  const recipient = roster.members.find(person => person.role === 'MEMBER');
  const meeting = await write(leader, teamPath + '/meetings', 'POST', {
    title: '공지 검증 회차', startsAt: null, callUrl: null, preparations: [],
  }, 201);
  const path = teamPath + '/meetings/' + meeting.id;
  const detail = address + path.slice('/api'.length);
  await leader.goto(detail);
  await button(leader, '통화 채팅').click();
  const chat = section(leader, '회차 채팅');
  await field(chat, '채팅 메시지').fill('자료 링크를 확인해 주세요.');
  await button(chat, '채팅 보내기').click();
  await chat.locator('.chat-bubble').getByText('자료 링크를 확인해 주세요.', { exact:true }).click({ button:'right' });
  await button(leader.getByRole('dialog', { name:'메시지 메뉴' }), '공지로 등록').click();
  const draft = leader.getByRole('dialog', { name:'선택한 채팅으로 공지 작성' });
  assert.equal(await field(draft, '공지 내용').inputValue(), '자료 링크를 확인해 주세요.');
  await field(draft, '공지 제목').fill('자료 검토 안내');
  await field(draft, recipient.displayName).check();
  await button(draft, '발송 내용 확인').click();
  const preview = leader.getByRole('dialog', { name: '공지 내용을 확인해 주세요' });
  await preview.getByText('받는 사람 · ' + recipient.displayName, { exact: true }).waitFor();
  await leader.screenshot({ path: resolve(output, '49-compose-review-desktop.png') });
  await button(preview, '공지 보내기').click();
  await status(chat, '1명의 알림함에 공지를 보냈어요.').waitFor();
  await button(leader, '채팅 닫기').click();

  await button(leader, '회차 공지 작성').click();
  const editor = leader.getByRole('form', { name: '회차 공지 작성' });
  await field(editor, '공지 제목').fill('취소할 전체 예약');
  await field(editor, '공지 내용').fill('이 공지는 보내지 않습니다.');
  await field(editor, '받는 사람').selectOption('TEAM');
  await field(editor, '발송 시점').selectOption('later');
  await field(editor, '예약 시간 (서울 기준)').fill(new Date(Date.now() + 86400000).toISOString().slice(0, 10) + 'T23:00');
  await button(editor, '발송 내용 확인').click();
  await button(preview, '공지 예약').click();
  await status(leader, '공지를 예약했어요.').waitFor();
  await leader.getByRole('link', { name: '팀 공지 내역' }).click();
  const history = section(leader, '공지 내역');
  const canceled = history.getByRole('listitem').filter({ hasText: '취소할 전체 예약' });
  await button(canceled, '예약 취소').click();
  await button(leader.getByRole('dialog'), '예약 취소 확정').click();
  await canceled.getByText('예약 취소', { exact: true }).waitFor();

  await leader.goto(detail);
  const attendance = section(leader, '참석 기록');
  await field(attendance, recipient.displayName).selectOption('ABSENT');
  await button(attendance, '참석 확정').click();
  await status(attendance, '참석 기록을 확정했어요.').waitFor();
  const minutes = section(leader, '회의록');
  await button(minutes, '회의록 초안 작성').click();
  await field(minutes, '결정 사항').fill('다음 모임에 자료를 같이 검토합니다.');
  await button(minutes, '초안 저장').click();
  await status(minutes, '팀장에게만 보이는 초안을 저장했어요.').waitFor();
  await write(leader, path + '/finalize', 'POST', { expectedVersion: 1, summary: '자료 검토 회차를 마쳤어요.',
    nextMeeting: { title: '다음 회차', startsAt: null, callUrl: null, preparations: [], materialIds: [] } }, 201, true);
  await leader.reload();
  await field(minutes, '확정된 불참자에게 회의록 안내').check();
  await button(minutes, '팀에 회의록 게시').click();
  await status(minutes, '불참 안내 결과는 팀 공지 내역에서 확인할 수 있어요.').waitFor();

  const inboxLink = member.getByRole('link', { name: '알림함', exact: true });
  await inboxLink.click();
  // The source chat and both team notices contribute to the shared unread total.
  await status(member, '읽지 않은 알림 3건').waitFor();
  await member.screenshot({ path: resolve(output, '49-combined-inbox-mobile.png') });
  await button(member, '통화 채팅 열기').click();
  await member.waitForURL(detail + '#meeting-chat');
  await member.goto(address + '/inbox');
  await status(member, '읽지 않은 알림 2건').waitFor();
  const overflow = await member.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  assert.equal(overflow, false);
  await member.screenshot({ path: resolve(output, '49-inbox-mobile.png') });
  await button(member, '회의록 열기').click();
  await member.waitForURL(url => url.hash.startsWith('#minutes-'));
  await section(member, '알림의 회의록').getByText('다음 모임에 자료를 같이 검토합니다.', { exact: true }).waitFor();
  await inboxLink.click();
  await status(member, '읽지 않은 알림 1건').waitFor();
  await button(member, '회의록 열기').click();
  await section(member, '알림의 회의록').getByText('다음 모임에 자료를 같이 검토합니다.', { exact: true }).waitFor();
  await inboxLink.click();
  await status(member, '읽지 않은 알림 1건').waitFor();
  await write(leader, teamPath + '/members/' + recipient.membershipId, 'DELETE', undefined, 204);
  await button(member, '회차 열기').click();
  await status(member, '읽지 않은 알림 0건').waitFor();
  await member.goto(detail);
  await member.getByRole('heading', { name: '회차를 열 수 없어요', exact: true }).waitFor();
  console.log('PASS chat-source direct notice, canceled whole-team schedule, absent minutes and read state in desktop/mobile Chrome');
  await leader.close();
  await member.close();
}
