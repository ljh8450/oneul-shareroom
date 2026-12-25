import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const field = (scope, name) => scope.getByLabel(name, { exact: true });
const region = (scope, name) => scope.getByRole('region', { name, exact: true });
const status = (scope, text) => scope.getByRole('status').filter({ hasText: text });

export async function exerciseLiveMeeting({ page, signIn, address, output }) {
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
    assert.equal(response.status(), expected, method + ' ' + path + ' ' + await response.text());
    return expected === 204 ? null : response.json();
  }

  const team = await write(leader, '/api/teams', 'POST', { name: '발표 협업 검증 팀' }, 201, true);
  const teamApi = '/api/teams/' + team.id;
  const invite = await write(leader, teamApi + '/invitations', 'POST', undefined, 201);
  const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
  await write(member, '/api/invitations/accept', 'POST', { token }, 200);
  const meeting = await write(leader, teamApi + '/meetings', 'POST', {
    title: '프로젝트 발표 회차', startsAt: null, callUrl: null, preparations: [],
  }, 201);
  const room = teamApi + '/meetings/' + meeting.id;
  await write(leader, room + '/materials', 'POST', { title: '실험 보고서', kind: 'REFERENCE', url: 'https://example.org/report' }, 201, true);
  const csrf = (await (await member.request.get(address + '/api/csrf')).json()).token;
  const png = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lCf0AAAAASUVORK5CYII=';
  const upload = await member.request.post(address + '/api/files', {
    headers: { 'X-CSRF-TOKEN': csrf, 'Idempotency-Key': randomUUID() },
    multipart: {
      scope: 'MEETING', meetingId: meeting.id, kind: 'CAPTURE',
      file: { name: '측정화면.png', mimeType: 'image/png', buffer: Buffer.from(png, 'base64') },
    },
  });
  assert.equal(upload.status(), 201);
  const detail = address + room.slice('/api'.length);
  const liveName = '발표와 회차 대화';
  await leader.goto(detail);
  await status(region(leader, liveName), '실시간 연결됨').waitFor();
  const draft = await write(member, room + '/drafts', 'POST', {
    kind: 'PRESENTATION', title: '측정 결과 공유', meetingPurpose: 'PROJECT', templateVersionId: null, sourceMaterialIds: [],
    interview: { role: 'PRESENTER', topic: '실험 결과', message: '두 환경의 차이를 확인해요.', evidence: '측정 기준을 비교해요.' },
  }, 201, true);
  await write(member, room + '/drafts/' + draft.id + '/share', 'PUT', { expectedVersion: 1 }, 200);
  const host = region(leader, liveName);
  await host.getByText('현장 참여 QR', { exact: true }).click();
  const qr = host.getByRole('img', { name: '회차 참여 QR 코드' });
  const screenshot = await qr.screenshot({ path: resolve(output, '54-meeting-qr.png') });
  const frontendRequire = createRequire(new URL('../frontend/package.json', import.meta.url));
  await leader.addScriptTag({ path: frontendRequire.resolve('jsqr') });
  const joinUrl = await leader.evaluate(async png => {
    const image = new Image();
    image.src = 'data:image/png;base64,' + png;
    await image.decode();
    const canvas = document.createElement('canvas');
    canvas.width = image.width;
    canvas.height = image.height;
    const context = canvas.getContext('2d');
    context.drawImage(image, 0, 0);
    const pixels = context.getImageData(0, 0, canvas.width, canvas.height);
    return window.jsQR(pixels.data, pixels.width, pixels.height)?.data;
  }, screenshot.toString('base64'));
  assert.equal(joinUrl, detail + '#live-stage');
  assert.equal(await host.getByRole('link', { name: '같은 회차 링크 열기' }).getAttribute('href'), joinUrl);
  await host.getByText('현장 참여 QR', { exact: true }).click();
  const outsider = await page({ width: 390, height: 844 });
  await outsider.goto(joinUrl);
  await signIn(outsider, 'repeat-f');
  await outsider.getByRole('heading', { name: '회차를 열 수 없어요', exact: true }).waitFor();
  assert.equal((await outsider.request.get(address + room + '/stage')).status(), 404);
  await outsider.close();
  const onsite = await page({ width: 390, height: 844 });
  await onsite.goto(joinUrl);
  await signIn(onsite, 'repeat-c');
  await onsite.waitForURL(joinUrl);
  await status(region(onsite, liveName), '실시간 연결됨').waitFor();
  await field(host, '발표할 팀 공유본').selectOption(draft.id);
  await button(host, '발표 시작').click();
  await region(leader, '현재 발표').getByText(/v1 · 1\/3장/).waitFor();

  await member.goto(address + '/today');
  await region(member, '진행 중인 발표').getByRole('link', { name: /프로젝트 발표 회차/ }).click();
  const viewer = region(member, liveName);
  await status(viewer, '실시간 연결됨').waitFor();
  await viewer.getByText(/v1 · 1\/3장/).waitFor();
  assert.equal(await button(viewer, '다음 슬라이드').count(), 0);
  await button(host, '다음 슬라이드').click();
  await viewer.getByText(/v1 · 2\/3장/).waitFor();
  await region(onsite, '현재 발표').getByText(/v1 · 2\/3장/).waitFor();
  await onsite.close();
  await member.context().setOffline(true);
  await status(viewer, '다시 연결하는 중').waitFor();
  await field(host, '발표 화면 모드').selectOption('DISCUSSION');
  await button(host, '다음 슬라이드').click();
  const offlineMessage = '연결이 끊긴 동안 보낸 메시지예요.';
  await write(leader, room + '/chat', 'POST', { body: offlineMessage }, 201, true);
  await viewer.getByText(/v1 · 2\/3장/).waitFor();
  assert.equal(await viewer.getByText(offlineMessage, { exact: true }).count(), 0);
  await member.context().setOffline(false);
  await viewer.getByText(/v1 · 3\/3장/).waitFor();
  await viewer.getByText('토론 모드', { exact: true }).waitFor();
  await button(member, '통화 채팅').click();
  await region(member,'회차 채팅').getByText(offlineMessage, { exact: true }).waitFor();
  await button(member,'채팅 닫기').click();
  const view = async label => {
    await member.getByRole('button',{name:'실시간',exact:true}).click();
    if (label !== '실시간') await member.getByRole('button',{name:label,exact:true}).click();
  };
  await view('피드백');

  const memberFeedback = region(member, '질문과 피드백');
  const hostFeedback = region(leader, '질문과 피드백');
  const feedbackBody = '비교 기준을 알려 주세요.';
  async function leaveFeedback(kind, setup) {
    await button(memberFeedback, '질문·피드백 남기기').click();
    const form = memberFeedback.getByRole('form', { name: '질문·피드백 등록' });
    await field(form, '피드백 위치').selectOption(kind);
    await setup?.(form);
    await field(form, '의견 내용').fill(feedbackBody);
    await button(form, '의견 등록').click();
    await status(memberFeedback, '위치와 함께 의견을 저장했어요.').waitFor();
  }
  await leaveFeedback('SLIDE');
  await leaveFeedback('DOCUMENT', async form => {
    await field(form, '자료 선택').selectOption({ label: '실험 보고서' });
    await field(form, '페이지').fill('2');
    await field(form, '문단').fill('측정 조건');
  });
  await leaveFeedback('CAPTURE', async form => {
    await field(form, '캡처 선택').selectOption({ label: '측정화면.png · v1' });
    await form.getByRole('img', { name: '측정화면.png' }).click();
    await field(form, '가로 위치 (%)').fill('25');
    await field(form, '세로 위치 (%)').fill('50');
  });
  await leaveFeedback('MEETING');
  await hostFeedback.getByText(/같은 의견 4건/).waitFor();
  for (const location of ['슬라이드 · 3장 · v1', '자료 페이지·문단 · 2쪽 · 측정 조건 · v1', '캡처 위치 · v1 · 가로 25% / 세로 50%', '회차 전체']) {
    await hostFeedback.getByText(location, { exact: true }).waitFor();
  }
  await button(hostFeedback, '해결로 표시').first().click();
  await memberFeedback.getByText('해결됨', { exact: true }).waitFor();
  await Promise.all([leader,member].map(tab=>button(tab,'통화 채팅').click()));
  await field(region(member, '회차 채팅'), '채팅 메시지').fill('두 번째 검토는 다음 회차에서 이어가요.');
  await button(member, '채팅 보내기').click();
  const hostChat = region(leader, '회차 채팅');
  const memberChat = region(member, '회차 채팅');
  await memberChat.getByText('두 번째 검토는 다음 회차에서 이어가요.', { exact:true }).waitFor();
  assert.equal(await memberChat.locator('.chat-actionable').count(), 0);
  const chatRow = hostChat.getByRole('listitem').filter({ hasText: '두 번째 검토는 다음 회차에서 이어가요.' });
  await chatRow.locator('.chat-bubble').click({ button:'right' });
  await button(leader.getByRole('dialog', { name:'메시지 메뉴' }), '공지로 등록').click();
  const noticeDraft = leader.getByRole('dialog', { name:'선택한 채팅으로 공지 작성' });
  assert.equal(await field(noticeDraft, '공지 내용').inputValue(), '두 번째 검토는 다음 회차에서 이어가요.');
  await button(noticeDraft,'공지 작성 닫기').click();
  await Promise.all([leader,member].map(tab=>button(tab,'채팅 닫기').click()));
  await host.screenshot({ path: resolve(output, '48-live-stage-desktop.png') });
  await memberFeedback.screenshot({ path: resolve(output, '48-feedback-mobile.png') });
  await member.reload();
  await button(member, '통화 채팅').click();
  await region(member, '회차 채팅').getByText('두 번째 검토는 다음 회차에서 이어가요.', { exact: true }).waitFor();
  await button(member, '채팅 닫기').click();
  await view('실시간');

  await button(host, '발표 종료').click();
  await region(member, '현재 발표').getByText('발표 종료', { exact: true }).waitFor();
  const finalized = await write(leader, room + '/finalize', 'POST', {
    expectedVersion: 1, summary: '발표 검증을 마쳤어요.',
    nextMeeting: { title: '비교 기준 다음 회차', startsAt: null, callUrl: null, preparations: [], materialIds: [] },
  }, 201, true);
  await leader.reload();
  for (const [target, label] of [['NEXT_PREPARATION', '다음 준비'], ['NEXT_AGENDA', '다음 안건']]) {
    await hostFeedback.getByRole('checkbox', { name: /같은 의견 4건/ }).check();
    await field(hostFeedback, '피드백을 옮길 곳').selectOption(target);
    await button(hostFeedback, '선택한 4건 옮기기').click();
    await status(hostFeedback, label + ' 1건에 연결했어요.').waitFor();
  }
  await hostFeedback.getByText('피드백 이동 이력', { exact: true }).click();
  await hostFeedback.getByRole('link', { name: '다음 안건 열기' }).first().click();
  await leader.waitForURL(url => url.pathname.endsWith(finalized.nextMeeting.id) && url.hash.startsWith('#agenda-'));
  await region(leader, '이어받은 안건').getByText(feedbackBody, { exact: true }).waitFor();
  await leader.locator('[id^="preparation-"]').filter({ hasText: feedbackBody }).waitFor();

  await view('피드백');
  await memberFeedback.getByRole('checkbox', { name: /같은 의견 4건/ }).check();
  await button(memberFeedback, '선택한 4건 옮기기').click();
  await status(memberFeedback, '내 할 일 1건에 연결했어요.').waitFor();
  await memberFeedback.getByText('피드백 이동 이력', { exact: true }).click();
  await memberFeedback.getByRole('link', { name: '내 할 일 열기' }).first().click();
  await member.waitForURL(url => url.pathname === '/today' && url.hash.startsWith('#task-'));
  await member.getByRole('article', { name: feedbackBody, exact: true }).waitFor();
  const nextRoom = teamApi + '/meetings/' + finalized.nextMeeting.id;
  await verifyLoadedHistory({ leader, member, write, address, room: nextRoom });

  const memberInfo = await (await member.request.get(address + teamApi)).json();
  const self = await (await member.request.get(address + '/api/me')).json();
  const membership = memberInfo.members.find(item => item.accountId === self.accountId || item.accountId === self.id);
  assert.ok(membership);
  await status(viewer, '실시간 연결됨').waitFor();
  await write(leader, teamApi + '/members/' + membership.membershipId, 'DELETE', undefined, 204);
  await member.getByRole('heading', { name: '회차를 열 수 없어요', exact: true }).waitFor();
  assert.equal(await viewer.count(), 0);
  assert.equal((await member.request.get(address + nextRoom + '/events')).status(), 404);
  await member.goto(joinUrl);
  await member.getByRole('heading', { name: '회차를 열 수 없어요', exact: true }).waitFor();
  assert.equal(await viewer.count(), 0);
  await member.screenshot({ path: resolve(output, '48-revoked-mobile.png') });
  console.log('PASS #54 decoded QR and remote link reach the same stage after sign-in; outsider and revoked member denied');
  await Promise.all([leader.close(), member.close()]);
  console.log('PASS #48 desktop/mobile stage sync, reconnect, feedback anchors, chat, deduplicated agenda and access revocation');
}

async function verifyLoadedHistory({ leader, member, write, address, room }) {
  await leader.goto(address + '/teams');
  const anchor = { kind: 'MEETING', referenceId: null, versionId: null, sourceVersion: null,
    pageOrSlide: null, paragraph: null, x: null, y: null };
  const oldestChat = '이전에 기록한 대화입니다.';
  const oldestFeedback = '이전에 기록한 질문입니다.';
  const draft = await write(leader, room + '/drafts', 'POST', {
    kind: 'PRESENTATION', title: '기록을 열어 둔 발표', meetingPurpose: 'PROJECT', templateVersionId: null, sourceMaterialIds: [],
    interview: { role: 'PRESENTER', topic: '후속 발표', message: '이전 논의를 돌아봐요.', evidence: '저장한 회차의 의견이에요.' },
  }, 201, true);
  await write(leader, room + '/drafts/' + draft.id + '/share', 'PUT', { expectedVersion: 1 }, 200);
  await write(leader, room + '/chat', 'POST', { body: oldestChat }, 201, true);
  const original = await write(leader, room + '/feedback', 'POST', { body: oldestFeedback, kind: 'QUESTION', anchor }, 201, true);
  for (let number = 1; number < 40; number++) {
    await write(leader, room + '/chat', 'POST', { body: '기록 대화 ' + number }, 201, true);
    await write(leader, room + '/feedback', 'POST', { body: '기록 의견 ' + number, kind: 'FEEDBACK', anchor }, 201, true);
  }

  await member.setViewportSize({width:1280,height:800});
  await member.goto(address + room.slice('/api'.length));
  await status(region(member, '발표와 회차 대화'), '실시간 연결됨').waitFor();
  await button(member,'통화 채팅').click();
  const chat = region(member, '회차 채팅');
  const feedback = region(member, '질문과 피드백');
  const pastChat = chat.getByText(oldestChat, { exact: true });
  const pastFeedback = feedback.getByRole('listitem').filter({ has: member.getByText('질문 · ' + oldestFeedback, { exact: true }) });
  assert.equal(await pastChat.count(), 0);
  await button(chat, '이전 메시지 더 보기').click();
  await pastChat.waitFor();
  await button(member,'채팅 접기').click();
  await button(feedback, '더 보기').click();
  await pastFeedback.waitFor();
  await button(member,'채팅 펼치기').click();

  const start = { status: 'LIVE', mode: 'SLIDES', materialId: draft.id, materialVersion: 1, slideIndex: 1, expectedVersion: 1 };
  const started = await write(leader, room + '/stage', 'PUT', start, 200);
  await write(leader, room + '/stage', 'PUT', { ...start, slideIndex: 2, expectedVersion: started.version }, 200);
  await region(member, '현재 발표').getByText(/v1 · 2\/3장/).waitFor();
  await write(leader, room + '/chat', 'POST', { body: '새로 도착한 대화입니다.' }, 201, true);
  await write(leader, room + '/feedback', 'POST', { body: '새로 도착한 의견입니다.', kind: 'FEEDBACK', anchor }, 201, true);
  await write(leader, room + '/feedback/' + original.id, 'PATCH', { status: 'RESOLVED', expectedVersion: 1 }, 200);
  await chat.getByText('새로 도착한 대화입니다.', { exact: true }).waitFor();
  await feedback.getByText('피드백 · 새로 도착한 의견입니다.', { exact: true }).waitFor();
  await pastFeedback.getByText('해결됨', { exact: true }).waitFor();
  await pastChat.waitFor();
  assert.equal(await chat.getByRole('listitem').count(), 41);
  await button(member,'채팅 닫기').click();
  await member.setViewportSize({width:390,height:844});
  await member.getByRole('button',{name:'실시간',exact:true}).click();
  console.log('PASS #48 live refresh preserves loaded history and updates feedback shifted to a third page');
}
