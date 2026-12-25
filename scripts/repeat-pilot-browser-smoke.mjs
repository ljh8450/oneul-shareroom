import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const role = (tab, kind, label) => tab.getByRole(kind, { name: label, exact: true });
const heading = (tab, label) => role(tab, 'heading', label);
const button = (tab, label) => role(tab, 'button', label);
const link = (tab, label) => role(tab, 'link', label);
const preparation = (tab, title) => role(tab, 'region', '회차 준비').getByRole('listitem')
  .filter({ has: tab.getByText(title, { exact: true }) });
const task = (tab, title) => role(tab, 'article', title);
const memo = card => card.getByLabel('개인 메모', { exact: true });
const openPreparation = card => card.locator('.preparation-toggle[aria-expanded="false"]').click();
const completion = card => role(card, 'checkbox', '완료');

export async function exerciseRepeatPilot({ page, signIn, address, output, allowExternal }) {
  const accounts = await Promise.all(['a', 'b', 'c', 'd', 'e', 'f'].map(async (account, index) => {
    const tab = await page(index % 2 === 0 ? { width: 1440, height: 900 } : { width: 390, height: 844 });
    await tab.goto(address + '/teams');
    await signIn(tab, 'repeat-' + account);
    await heading(tab, '내 팀').waitFor();
    assert.equal((await tab.request.get(address + '/api/me')).status(), 200);
    const { token } = await read(tab, '/api/csrf');
    return { tab, token, name: '반복 모임 검증 ' + account.toUpperCase() };
  }));
  const [leader, assignee, , , , outsider] = accounts;

  async function read(tab, path, expected = 200) {
    const response = await tab.request.get(address + path);
    assert.equal(response.status(), expected, path);
    return response.json();
  }

  async function write(actor, path, data, expected, { method = 'POST', keyed = false } = {}) {
    const headers = { 'X-CSRF-TOKEN': actor.token };
    if (keyed) headers['Idempotency-Key'] = randomUUID();
    const response = await actor.tab.request.fetch(address + path, { method, data, headers });
    assert.equal(response.status(), expected, path);
    return expected === 204 ? null : response.json();
  }

  async function capture(tab, detail, title) {
    if (detail) await tab.goto(detail);
    await button(preparation(tab, title), '내 오늘에 담기').click();
    await tab.waitForURL(url => url.pathname === '/today' && url.hash.startsWith('#task-'));
    const id = new URL(tab.url()).hash.slice('#task-'.length);
    assert.equal(await task(tab, title).getAttribute('id'), 'task-' + id);
    return id;
  }

  async function checkPrivateResourcesDenied(actor, teamApi, firstApi, nextApi) {
    for (const path of [teamApi, teamApi + '/meetings', firstApi, nextApi, teamApi + '/materials']) {
      assert.equal((await read(actor.tab, path, 404)).code, 'NOT_FOUND');
    }
    await actor.tab.goto(address + nextApi.slice('/api'.length));
    await heading(actor.tab, '회차를 열 수 없어요').waitFor();
    assert.equal(await role(actor.tab, 'region', '회차 자료').count(), 0);
  }

  for (const size of [2, 3, 4, 5]) {
    const participants = accounts.slice(0, size);
    const team = await write(leader, '/api/teams', { name: `반복 모임 ${size}인` }, 201, { keyed: true });
    const teamApi = '/api/teams/' + team.id;
    for (const member of participants.slice(1)) {
      const invite = await write(leader, teamApi + '/invitations', undefined, 201);
      const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
      assert.ok(token);
      await write(member, '/api/invitations/accept', { token }, 200);
    }
    const { members } = await read(leader.tab, teamApi);
    assert.equal(members.length, size);
    const assigneeId = members.find(member => member.displayName === assignee.name).membershipId;
    const commonTitle = `${size}인 공통 읽기`;
    const assignedTitle = `${size}인 담당 자료 정리`;
    const firstTitle = `${size}인 첫 회차`;
    const nextTitle = `${size}인 둘째 회차`;
    const materialTitle = `${size}인 지난 자료`;
    const original = `https://study.example.test/repeat-pilot/${size}`;
    const day = new Date(Date.now() + 4 * 86_400_000).toISOString().slice(0, 10);
    const firstStart = day + 'T11:00:00Z';
    const movedStart = day + 'T12:00:00Z';
    const fixedDue = day + 'T09:00:00Z';
    const first = await write(leader, teamApi + '/meetings', {
      title: firstTitle, startsAt: null, callUrl: null, preparations: [],
    }, 201);
    const firstApi = teamApi + '/meetings/' + first.id;
    const material = await write(leader, firstApi + '/materials', {
      title: materialTitle, kind: 'REFERENCE', url: original,
    }, 201, { keyed: true });
    assert.equal(material.sourceMeetingId, first.id);
    const { nextMeeting } = await write(leader, firstApi + '/finalize', {
      expectedVersion: first.version, summary: '다음 모임에서 지난 자료를 이어 읽는다.',
      nextMeeting: {
        title: nextTitle, startsAt: firstStart, callUrl: 'https://study.example.test/call',
        materialIds: [material.id],
        preparations: [
          { title: commonTitle, assigneeMembershipId: null, dueKind: 'MEETING_START', fixedDueAt: null },
          { title: assignedTitle, assigneeMembershipId: assigneeId, dueKind: 'FIXED', fixedDueAt: fixedDue },
        ],
      },
    }, 201, { keyed: true });
    const nextApi = teamApi + '/meetings/' + nextMeeting.id;
    const detail = address + nextApi.slice('/api'.length);
    const firstDetail = address + firstApi.slice('/api'.length);
    const initialDetail = await read(leader.tab, nextApi);
    const assignedPreparation = initialDetail.preparations.find(item => item.title === assignedTitle);
    const assignedCapture = nextApi + '/preparations/' + assignedPreparation.id + '/capture';

    const initialTasks = await Promise.all(participants.map(async ({ tab, name }) => {
      await tab.goto(detail);
      await heading(tab, nextTitle).waitFor();
      await tab.locator(`time[datetime="${firstStart}"]`).first().waitFor();
      const id = await capture(tab, detail, commonTitle);
      assert.equal(await capture(tab, detail, commonTitle), id);
      const card = task(tab, commonTitle);
      const note = `${name}의 개인 착수 기록`;
      await openPreparation(card);
      await memo(card).fill(note);
      await button(card, '메모 저장').click();
      await card.getByText('메모를 저장했어요.', { exact: true }).waitFor();
      if (tab === assignee.tab) {
        await completion(card).click();
        await card.getByText('완료로 표시했어요.', { exact: true }).waitFor();
        assert.equal(await completion(card).isChecked(), true);
      }
      const saved = await read(tab, '/api/today/tasks/' + id);
      return { id, note, completedAt: saved.completedAt, version: saved.version };
    }));
    assert.equal(new Set(initialTasks.map(item => item.id)).size, size);
    // In a pair, the assignee reads the original before first capturing the assigned task.
    let assignedId;
    if (size > 2) {
      assignedId = await capture(assignee.tab, detail, assignedTitle);
      assert.equal(await capture(assignee.tab, detail, assignedTitle), assignedId);
    }
    for (const actor of participants.filter(actor => actor !== assignee)) {
      assert.equal((await write(actor, assignedCapture, undefined, 403)).code, 'FORBIDDEN');
      await actor.tab.goto(detail);
      const assigned = preparation(actor.tab, assignedTitle);
      await assigned.waitFor();
      assert.equal(await button(assigned, '내 오늘에 담기').count(), 0);
    }

    await write(leader, nextApi + '/schedule', {
      startsAt: movedStart, callUrl: nextMeeting.callUrl, expectedVersion: nextMeeting.version,
    }, 200, { method: 'PUT' });
    await Promise.all(participants.map(async ({ tab }, index) => {
      await tab.goto(detail);
      await tab.locator(`time[datetime="${movedStart}"]`).first().waitFor();
      assert.equal(tab.url(), detail);
      const current = await read(tab, nextApi);
      assert.equal(current.meeting.previousMeetingId, first.id);
      assert.deepEqual(current.materials, [material]);
      const takeEvidence = size === 5 && index === 2;
      if (takeEvidence) await tab.screenshot({ path: resolve(output, '40-second-round.png'), fullPage: true });
      await link(tab, '이전 회차 보기').click();
      await heading(tab, firstTitle).waitFor();
      assert.equal(tab.url(), firstDetail);
      const originalLink = link(tab, materialTitle + ' 원문 열기 (새 탭)');
      assert.equal(await originalLink.getAttribute('href'), original);
      if (takeEvidence) await tab.screenshot({ path: resolve(output, '40-first-round-source.png'), fullPage: true });
      await tab.context().route(original, route => route.fulfill({
        contentType: 'text/html; charset=utf-8',
        body: '<main><h1>합성 스터디 자료</h1><p>지난 회차에서 공유한 본문입니다.</p></main>',
      }));
      allowExternal(tab);
      const opened = tab.waitForEvent('popup');
      await originalLink.click();
      const source = await opened;
      await heading(source, '합성 스터디 자료').waitFor();
      await source.getByText('지난 회차에서 공유한 본문입니다.', { exact: true }).waitFor();
      assert.equal(source.url(), original);
      await source.close();
      await tab.context().unroute(original);

      const resume = link(tab, '다음 회차 준비로 이동');
      await resume.scrollIntoViewIfNeeded();
      if (size === 2 && tab === assignee.tab) await tab.screenshot({ path: resolve(output, '155-return.png') });
      await resume.click();
      await tab.waitForURL(detail + '#preparations');
      await tab.locator('#preparations:focus').waitFor();
      await tab.locator(`time[datetime="${movedStart}"]`).first().waitFor();
      if (size === 2 && tab === assignee.tab) {
        await role(tab, 'region', '회차 준비').screenshot({ path: resolve(output, '155-preparations.png') });
        assignedId = await capture(tab, null, assignedTitle);
        const assignedCard = task(tab, assignedTitle);
        await openPreparation(assignedCard);
        await memo(assignedCard).fill('지난 자료 본문에서 질문 한 개 고르기');
        await button(assignedCard, '메모 저장').click();
        await assignedCard.getByText('메모를 저장했어요.', { exact: true }).waitFor();
        await tab.reload();
        await assignedCard.waitFor();
        await openPreparation(assignedCard);
        assert.equal(await memo(assignedCard).inputValue(), '지난 자료 본문에서 질문 한 개 고르기');
        await assignedCard.screenshot({ path: resolve(output, '155-started.png') });
      } else {
        await link(tab, '오늘').click();
      }
      const card = task(tab, commonTitle);
      await card.locator(`time[datetime="${movedStart}"]`).waitFor();
      const prior = initialTasks[index];
      assert.equal(await card.count(), 1);
      assert.equal(await card.getAttribute('id'), 'task-' + prior.id);
      await openPreparation(card);
      assert.equal(await memo(card).inputValue(), prior.note);
      assert.equal(await completion(card).isChecked(), prior.completedAt !== null);
      const today = await read(tab, '/api/today');
      assert.equal(today.tasks.filter(item => item.source?.meetingId === nextMeeting.id).length,
        tab === assignee.tab ? 2 : 1);
      assert.ok(initialTasks.every((item, other) => other === index || !today.tasks.some(row => row.id === item.id)));
      if (tab === assignee.tab) await task(tab, assignedTitle).locator(`time[datetime="${fixedDue}"]`).waitFor();
      if (size === 5 && tab === assignee.tab) {
        await card.screenshot({ path: resolve(output, '40-personal-preparation.png') });
      }
    }));
    console.log(`PASS #40 ${size} participants retain one common preparation each and reopen the first-round source`);

    const assigneeTask = initialTasks[1];
    const privatePath = '/api/today/tasks/' + assigneeTask.id;
    for (const actor of [leader, outsider]) {
      assert.equal((await read(actor.tab, privatePath, 404)).code, 'NOT_FOUND');
      assert.equal((await write(actor, privatePath, {
        memo: '다른 계정의 수정 시도', expectedVersion: assigneeTask.version,
      }, 404, { method: 'PATCH' })).code, 'NOT_FOUND');
    }
    await checkPrivateResourcesDenied(outsider, teamApi, firstApi, nextApi);
    if (size === 5) {
      await outsider.tab.screenshot({ path: resolve(output, '40-outsider-denied.png'), fullPage: true });
    }
    await write(leader, teamApi + '/members/' + assigneeId, undefined, 204, { method: 'DELETE' });
    await checkPrivateResourcesDenied(assignee, teamApi, firstApi, nextApi);
    const retained = await read(assignee.tab, privatePath);
    assert.equal(retained.memo, assigneeTask.note);
    assert.equal(retained.completedAt, assigneeTask.completedAt);
    assert.equal(retained.source, null);
    assert.equal(retained.dueAt, null);
    assert.equal((await read(assignee.tab, '/api/today/tasks/' + assignedId)).dueAt, null);
    console.log(`PASS #40 ${size} participants enforce assignment, outsider and removal boundaries, and memo privacy`);
  }
}
