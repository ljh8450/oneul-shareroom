import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const field = (scope, name) => scope.getByLabel(name, { exact: true });
const region = (scope, name) => scope.getByRole('region', { name, exact: true });
const status = (scope, text) => scope.getByRole('status').filter({ hasText: text });

export async function exerciseMeetingDrafts({ page, signIn, address, output }) {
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

  const team = await write(leader, '/api/teams', 'POST', { name: '문서 초안 브라우저 검증' }, 201, true);
  const teamApi = '/api/teams/' + team.id;
  const invite = await write(leader, teamApi + '/invitations', 'POST', undefined, 201);
  const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
  await write(member, '/api/invitations/accept', 'POST', { token }, 200);
  const meeting = await write(leader, teamApi + '/meetings', 'POST', {
    title: '문서를 준비할 회차', startsAt: null, callUrl: null, preparations: [],
  }, 201);
  const meetingApi = teamApi + '/meetings/' + meeting.id;
  const draftApi = meetingApi + '/drafts';
  const detail = address + meetingApi.slice('/api'.length);
  const template = await write(leader, teamApi + '/templates', 'POST', {
    title: '논문 스터디 양식', kind: 'STUDY_AGENDA', body: '선택한 양식의 원문',
  }, 201, true);
  await write(leader, meetingApi + '/materials', 'POST', {
    title: '읽을 원문', kind: 'REFERENCE', url: 'https://example.org/paper#section-two',
  }, 201, true);
  const csrf = (await (await member.request.get(address + '/api/csrf')).json()).token;
  const uploaded = await member.request.post(address + '/api/files', {
    headers: { 'X-CSRF-TOKEN': csrf, 'Idempotency-Key': randomUUID() },
    multipart: {
      scope: 'MEETING', meetingId: meeting.id, kind: 'ATTACHMENT',
      file: { name: '측정근거.txt', mimeType: 'text/plain', buffer: Buffer.from('공개 참고 자료 v1') },
    },
  });
  assert.equal(uploaded.status(), 201);

  await member.goto(detail);
  const memberPanel = region(member, '회의 준비 문서');
  await button(memberPanel, '회의 문서 만들기').click();
  const create = memberPanel.getByRole('form', { name: '회의 문서 초안', exact: true });
  await field(create, '회의 주제').fill('논문 스터디 준비');
  await field(create, '회차 목적').selectOption('STUDY');
  await field(create, '참고 양식').selectOption(template.latestVersionId);
  await create.getByText('원문 링크와 파일 선택 · 0/30', { exact: true }).click();
  await field(create, '읽을 원문').check();
  await field(create, '측정근거.txt · v1').check();
  await member.route(address + draftApi, async route => {
    assert.equal(route.request().method(), 'POST');
    await route.fulfill({ status: 503, json: { code: 'SERVER_ERROR' } });
  }, { times: 1 });
  await button(create, '예시 초안 만들기').click();
  await create.getByRole('alert').waitFor();
  assert.equal(await field(create, '회의 주제').inputValue(), '논문 스터디 준비');
  assert.equal(await field(create, '참고 양식').inputValue(), template.latestVersionId);
  assert.equal(await field(create, '읽을 원문').isChecked(), true);
  await button(create, '예시 초안 만들기').click();
  await status(memberPanel, '작성자에게만 보이는 초안을 만들었어요.').waitFor();
  const draft = (await (await member.request.get(address + draftApi)).json()).items[0];
  const path = draftApi + '/' + draft.id;
  assert.equal((await leader.request.get(address + path)).status(), 404);

  const editor = memberPanel.getByRole('form', { name: '초안 편집', exact: true });
  await field(editor, '문서 제목').fill('내가 편집한 논문 안건');
  await write(member, path, 'PUT', {
    title: '다른 탭에서 편집한 제목', blocks: draft.blocks, interview: null, expectedVersion: 1,
  }, 200);
  await button(editor, '초안 저장').click();
  await status(memberPanel, '작성 중인 내용은 유지했어요.').waitFor();
  assert.equal(await field(editor, '문서 제목').inputValue(), '내가 편집한 논문 안건');
  await button(memberPanel, '최신 초안 확인').click();
  await memberPanel.getByText('다른 탭에서 편집한 제목 · 최신 v2', { exact: true }).waitFor();
  await button(memberPanel, '내 입력으로 편집 계속').click();
  await button(editor, '초안 저장').click();
  await status(memberPanel, '편집한 초안을 저장했어요.').waitFor();
  await button(editor, '공유 미리보기').click();
  const approval = region(memberPanel, '공유 미리보기');
  await approval.getByText('선택한 양식의 원문', { exact: true }).waitFor();
  await button(approval, '이 버전 공유').click();
  await status(memberPanel, '검토한 버전을 팀에 공유했어요.').waitFor();
  await button(editor, '편집 닫기').click();
  await memberPanel.getByText('내가 편집한 논문 안건 · v3', { exact: true }).click();
  const originalLink = memberPanel.getByRole('link', { name: '읽을 원문 원문 열기', exact: true });
  const openOriginal = await member.request.get(address + await originalLink.getAttribute('href'), { maxRedirects: 0 });
  assert.equal(openOriginal.status(), 303);
  assert.equal(openOriginal.headers().location, 'https://example.org/paper#section-two');
  await member.screenshot({ path: resolve(output, '47-study-agenda-mobile.png'), fullPage: true });

  await leader.goto(detail);
  const leaderPanel = region(leader, '회의 준비 문서');
  await leaderPanel.getByText('내가 편집한 논문 안건 · v3', { exact: true }).waitFor();
  assert.equal(await button(leaderPanel, '내가 편집한 논문 안건 초안 편집').count(), 0);
  assert.equal((await (await leader.request.get(address + path)).json()).sources.length, 2);

  async function present(scope, role, topic) {
    await button(scope, '발표자료 인터뷰').click();
    const form = scope.getByRole('form', { name: '발표자료 인터뷰', exact: true });
    await field(form, '회차 목적').selectOption('PROJECT');
    await field(form, '발표 역할').selectOption(role);
    await field(form, '발표 주제').fill(topic);
    await field(form, '핵심 메시지').fill('다음 단계와 판단 기준을 공유한다.');
    await field(form, '근거 또는 사례').fill('비교한 결과의 표를 확인한다.');
    await button(form, '예시 초안 만들기').click();
    await status(scope, '작성자에게만 보이는 초안을 만들었어요.').waitFor();
  }

  await present(leaderPanel, 'FACILITATOR', '진행자 프로젝트 발표');
  const facilitator = leaderPanel.getByRole('group', { name: '슬라이드 1', exact: true });
  await field(facilitator, '발표 노트').fill('비교 순서와 질문 받을 시간을 먼저 안내한다.');
  await button(leaderPanel, '초안 저장').click();
  await status(leaderPanel, '편집한 초안을 저장했어요.').waitFor();
  await leader.screenshot({ path: resolve(output, '47-facilitator-edit-desktop.png'), fullPage: true });
  await button(leaderPanel, '편집 닫기').click();
  await member.reload();
  await present(memberPanel, 'PRESENTER', '발표자 프로젝트 결과');
  const presenter = memberPanel.getByRole('group', { name: '슬라이드 2', exact: true });
  assert.equal(await field(presenter, '제목').inputValue(), '발표 사례');
  await button(memberPanel, '공유 미리보기').click();
  await button(region(memberPanel, '공유 미리보기'), '이 버전 공유').click();
  await status(memberPanel, '검토한 버전을 팀에 공유했어요.').waitFor();
  await leader.reload();
  await leaderPanel.getByText('발표자 프로젝트 결과 · v1', { exact: true }).click();
  await leaderPanel.getByText('프로젝트 · 발표자 · 팀 공유', { exact: true }).waitFor();
  console.log('PASS #47 author-only editing, saved versions, source references, role-based notes, error recovery and team approval');
}
