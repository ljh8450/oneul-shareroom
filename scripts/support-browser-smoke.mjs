import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const link = (scope, name) => scope.getByRole('link', { name, exact: true });
const field = (scope, name) => scope.getByLabel(name, { exact: true });
const section = (scope, name) => scope.getByRole('region', { name, exact: true });
const status = (scope, message) => scope.getByRole('status').filter({ hasText: message });

export async function exerciseSupport({ page, signIn, address, oidc, output }) {
  const [leader, member, operator] = await Promise.all(['repeat-a', 'repeat-c', 'repeat-b'].map(async (account, index) => {
    const tab = await page(index === 1 ? { width: 390, height: 844 } : { width: 1440, height: 900 });
    await tab.goto(address);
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
    return response.json();
  }

  const team = await write(leader, '/api/teams', 'POST', { name: '문의 검증 팀' }, 201, true);
  const teamPath = '/api/teams/' + team.id;
  const invite = await write(leader, teamPath + '/invitations', 'POST', undefined, 201);
  const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
  await write(member, '/api/invitations/accept', 'POST', { token }, 200);
  const meeting = await write(leader, teamPath + '/meetings', 'POST', {
    title: '운영 검증 회차', startsAt: null, callUrl: null, preparations: [],
  }, 201);
  const path = teamPath + '/meetings/' + meeting.id;
  const detail = address + path.slice('/api'.length);
  await write(member, '/api/push/subscriptions', 'POST', {
    endpoint: 'https://push.example.test/operations-browser', keys: {
      p256dh: 'BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4',
      auth: 'BTBZMqHH6r4Tts7J_aSIgg',
    },
  }, 201);
  const dispatch = await write(leader, path + '/notices', 'POST', {
    title: '운영 검증 공지', body: '자료를 확인해 주세요.', audience: 'TEAM', membershipIds: [], deliverAt: null, sourceMessageId: null,
  }, 202, true);
  const operatorAccount = await (await operator.request.get(address + '/api/me')).json();
  const fixture = await fetch(new URL('/browser-fixture/support', oidc), {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ teamId: team.id, operatorId: operatorAccount.id, dispatchId: dispatch.id }),
  });
  assert.equal(fixture.status, 200);

  await link(member, '알림함').click();
  await link(member, '알림 문의하기').click();
  const form = section(member, '문의 등록');
  await field(form, '팀').selectOption(team.id);
  await field(form, '관련 회차').selectOption(meeting.id);
  await field(form, '문의 제목').fill('기기에서 알림을 받지 못했어요');
  await field(form, '문의 내용').fill('알림함에는 있지만 기기에 표시되지 않았어요.');
  await button(form, '문의 보내기').click();
  await status(form, '문의를 접수했어요.').waitFor();
  await operator.reload();
  await link(operator, '운영').click();
  await button(operator, '문의 열기').click();
  const ticket = section(operator, '문의 상세');
  await ticket.getByText('HTTP_503', { exact: true }).waitFor();
  await ticket.getByText('확인되지 않음', { exact: true }).waitFor();
  const inlineCheckbox = await field(ticket, '문의도 완료 처리').evaluate(input =>
    getComputedStyle(input.parentElement).display === 'flex'
      && input.getBoundingClientRect().left - input.parentElement.getBoundingClientRect().left < 16);
  assert.equal(inlineCheckbox, true);
  await operator.screenshot({ path: resolve(output, '50-operator-delivery-desktop.png'), fullPage: true });
  if (process.env.SHAREROOM_INCIDENT_BROWSER_SMOKE === '1') {
    const incidentPanel = section(ticket, 'GitHub 이슈 연결');
    await field(incidentPanel, '장애 유형').selectOption('DELIVERY_DELAY');
    await field(incidentPanel, '구성 요소').selectOption('PUSH');
    await button(incidentPanel, 'GitHub 이슈 만들기').click();
    const dialog = operator.getByRole('dialog', { name: 'GitHub 이슈 등록을 요청할까요?' });
    assert.equal(await dialog.getByText('알림함에는 있지만 기기에 표시되지 않았어요.', { exact: true }).count(), 0);
    await operator.screenshot({ path: resolve(output, '51-incident-promotion.png') });
    const queued = operator.waitForResponse(response => response.request().method() === 'POST'
      && response.url().endsWith('/incident') && response.status() === 202);
    await button(dialog, '등록 요청').click();
    const { incident } = await (await queued).json();
    await status(incidentPanel, '등록 대기').waitFor();
    const linked = await fetch(new URL('/browser-fixture/incident', oidc), {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ incidentId: incident.id }),
    });
    assert.equal(linked.status, 200);
    await button(incidentPanel, '이슈 연결 상태 새로고침').click();
    await link(incidentPanel, 'GitHub 이슈 #77 ↗').waitFor();
  }
  await button(ticket, '실패 발송 재시도').click();
  await status(ticket, '실패한 발송을 다시 예약했어요.').waitFor();
  await field(ticket, '답변').fill('발송을 다시 예약했어요. 알림함에서 공지를 확인할 수 있어요.');
  await field(ticket, '문의도 완료 처리').check();
  await button(ticket, '답변 저장').click();
  await status(ticket, '답변을 남기고 문의를 완료했어요.').waitFor();
  await button(member, '내 문의 새로고침').click();
  await section(member, '내 문의').getByText('기기에서 알림을 받지 못했어요', { exact: true }).click();
  const reply = member.getByText('발송을 다시 예약했어요. 알림함에서 공지를 확인할 수 있어요.', { exact: true });
  await reply.waitFor();
  assert.equal(await member.evaluate(() => document.documentElement.scrollWidth > window.innerWidth), false);
  await reply.evaluate(node => node.scrollIntoView({ block: 'center' }));
  await member.screenshot({ path: resolve(output, '50-member-reply-mobile.png') });

  await button(operator, '자동화 현황').click();
  await button(operator, '실행 이력 열기').click();
  const run = section(operator, '실행 상세');
  await run.getByText('발송 재예약', { exact: true }).waitFor();
  await field(run, '확인 요청 내용').fill('이 회차의 참석을 확정해 주세요.');
  await button(run, '팀장에게 요청').click();
  await status(run, '팀장 확인 요청을 등록했어요.').waitFor();
  await leader.goto(address + teamPath.slice('/api'.length));
  const review = section(leader, '팀장 확인 요청');
  await button(review, '확인 완료').click();
  await review.getByRole('alert').filter({ hasText: '먼저 확정해 주세요' }).waitFor();
  await link(review, '관련 회차 열기').click();
  await leader.waitForURL(detail);
  await button(section(leader, '참석 기록'), '참석 확정').click();
  await status(section(leader, '참석 기록'), '참석 기록을 확정했어요.').waitFor();
  await leader.goto(address + teamPath.slice('/api'.length));
  await button(review, '확인 완료').click();
  await status(review, '확인 요청을 완료했어요.').waitFor();
  await button(run, '실행 이력 새로고침').click();
  await run.getByText('팀장 확인 완료', { exact: true }).waitFor();
  if (process.env.SHAREROOM_INCIDENT_BROWSER_SMOKE === '1') {
    await button(operator, '서비스 장애').click();
    const incidentRow = section(operator, '장애 기록').getByRole('listitem')
      .filter({ has: operator.getByText('발송 지연·실패 · 푸시', { exact: true }) });
    await button(incidentRow, '장애 열기').click();
    const incidentDetail = section(operator, '장애 상세');
    await button(incidentDetail, '복구 확인').click();
    await button(operator.getByRole('dialog'), '복구 기록').click();
    await status(incidentDetail, '복구 확인').waitFor();
    await link(incidentDetail, 'GitHub 이슈 #77 ↗').waitFor();
    await operator.screenshot({ path: resolve(output, '51-incident-recovered.png'), fullPage: true });
    console.log('PASS sanitized incident promotion, GitHub link visibility and retained recovery history');
    const failureTeam = await write(leader, '/api/teams', 'POST', { name: '회차 오류 확인 팀' }, 201, true);
    const failure = await write(leader, '/api/teams/' + failureTeam.id + '/meetings', 'POST', {
      title: 'smoke-failed-meeting', startsAt: null, callUrl: null, preparations: [],
    }, 500);
    assert.equal(failure.code, 'SERVER_ERROR');
    await leader.goto(address + '/support');
    const myTickets = section(leader, '내 문의');
    await field(myTickets, '회차 저장 요청 번호').fill(failure.requestId);
    await field(section(operator, '장애 기록'), '회차 저장 요청 번호').fill(failure.requestId);
    const deadline = Date.now() + 15000;
    const lookupUrl = address + '/api/operator/incidents/by-request/' + failure.requestId;
    let lookup = await operator.request.get(lookupUrl);
    while (lookup.status() === 404 && Date.now() < deadline) {
      await new Promise(done => setTimeout(done, 150));
      lookup = await operator.request.get(lookupUrl);
    }
    assert.equal(lookup.status(), 200);
    assert.equal((await lookup.json()).incident.kind, 'REQUEST_FAILURE');
    await button(section(operator, '장애 기록'), '처리 상태 조회').click();
    await incidentDetail.getByText('요청 오류 · 회차', { exact: false }).first().waitFor();
    await operator.screenshot({ path: resolve(output, '68-operator-lookup.png'), fullPage: true });
    await button(incidentDetail, '복구 확인').click();
    await button(operator.getByRole('dialog'), '복구 기록').click();
    await status(incidentDetail, '복구 확인').waitFor();
    await button(myTickets, '처리 상태 조회').click();
    await status(myTickets, '장애 복구를 확인했어요').waitFor();
    await leader.screenshot({ path: resolve(output, '68-user-recovery.png'), fullPage: true });
  }
  await member.goto(address + '/operations');
  await member.getByRole('heading', { name: '운영 화면을 열 수 없어요', exact: true }).waitFor();
  console.log('PASS scoped support ticket, operator retry and reply, leader confirmation and mobile member response');
  await Promise.all([leader.close(), member.close(), operator.close()]);
}
