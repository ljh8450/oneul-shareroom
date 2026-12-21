import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const firstDay = '2030-06-12';
const nextDay = '2030-06-13';
const today = '/today';
const planner = '/api/planner';
const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const heading = (scope, name) => scope.getByRole('heading', { name, exact: true });
const label = (scope, name) => scope.getByLabel(name, { exact: true });
const article = (scope, name) => scope.getByRole('article', { name, exact: true });
const dialog = (scope, name) => scope.getByRole('dialog', { name, exact: true });

export async function exercisePlanner({ page, signIn, address, output }) {
  const [desktop, mobile, other] = await Promise.all(['repeat-e', 'repeat-e', 'repeat-f'].map(async (account, index) => {
    const tab = await page(index === 0 ? { width: 1440, height: 900 } : { width: 390, height: 844 });
    await tab.goto(address + '/teams');
    await signIn(tab, account);
    await heading(tab, '내 팀').waitFor();
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    return { tab, token };
  }));

  async function write(actor, path, method, data, expected, keyed = false) {
    const headers = { 'X-CSRF-TOKEN': actor.token };
    if (keyed) headers['Idempotency-Key'] = randomUUID();
    const response = await actor.tab.request.fetch(address + path, { method, data, headers });
    assert.equal(response.status(), expected, `${method} ${path}`);
    if (expected !== 204) return response.json();
  }

  async function readDay(actor, date) {
    const response = await actor.tab.request.get(address + planner + '/days/' + date);
    assert.equal(response.status(), 200);
    return response.json();
  }

  async function selectDate(tab, date) {
    await label(tab, '볼 날짜').fill(date);
    await tab.waitForURL(address + today + '#date-' + date);
    await heading(tab, '일정').waitFor();
  }

  const team = await write(desktop, '/api/teams', 'POST', { name: '날짜별 계획 테스트 팀' }, 201, true);
  const teamPath = '/api/teams/' + team.id;
  const invite = await write(desktop, teamPath + '/invitations', 'POST', undefined, 201);
  const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
  await write(other, '/api/invitations/accept', 'POST', { token }, 200);
  await write(desktop, teamPath + '/meetings', 'POST', {
    title: '팀 회차 · 오후 일정', startsAt: firstDay + 'T15:00:00+09:00', callUrl: null, preparations: [],
  }, 201);

  const wide = desktop.tab;
  await wide.goto(address + today);
  await selectDate(wide, firstDay);
  await wide.getByText('날짜별 진행률 0 / 0 완료', { exact: true }).waitFor();
  const name = '하루 계획에 한 번만 표시';
  await button(wide, '할 일 추가').click();
  const create = dialog(wide, '할 일 추가');
  assert.equal(await label(create, '할 날짜').isVisible(), true);
  assert.equal(await label(create, '할 날짜').inputValue(), firstDay);
  await label(create, '할 일 제목').fill(name);
  await label(create, '기한 (선택)').fill(firstDay + 'T20:00');
  await label(create, '메모 (선택)').fill('처음 입력한 메모');
  let firstKey;
  await wide.route(address + planner + '/tasks', async route => {
    firstKey = route.request().headers()['idempotency-key'];
    assert.equal((await route.fetch()).status(), 201);
    await route.fulfill({ status: 502, json: { code: 'SERVER_ERROR' } });
  }, { times: 1 });
  await button(create, '저장').click();
  await create.getByRole('alert').waitFor();
  assert.equal(await label(create, '할 일 제목').inputValue(), name);
  assert.equal(await label(create, '메모 (선택)').inputValue(), '처음 입력한 메모');
  await wide.reload();
  await button(wide, '할 일 추가').click();
  await label(create, '할 일 제목').fill(name);
  await label(create, '기한 (선택)').fill(firstDay + 'T20:00');
  await label(create, '메모 (선택)').fill('처음 입력한 메모');
  const replay = wide.waitForResponse(response => response.url() === address + planner + '/tasks'
    && response.request().method() === 'POST');
  await button(create, '저장').click();
  const recovered = await replay;
  assert.equal(recovered.status(), 200);
  assert.ok(firstKey);
  assert.equal(recovered.request().headers()['idempotency-key'], firstKey);
  await create.waitFor({ state: 'hidden' });
  await wide.getByText('날짜별 진행률 0 / 1 완료', { exact: true }).waitFor();
  await article(wide, name).waitFor();
  assert.equal(await article(wide, name).count(), 1);
  assert.equal((await readDay(desktop, firstDay)).tasks.length, 1);
  const completion = article(wide, name).getByRole('checkbox', { name: '완료' });
  await completion.click();
  await wide.getByText('날짜별 진행률 1 / 1 완료', { exact: true }).waitFor();
  assert.equal(await completion.isChecked(), true);

  const previous = (await readDay(desktop, firstDay)).tasks[0];
  await button(wide, name + ' 편집').click();
  const edit = dialog(wide, '할 일 편집');
  assert.equal(await label(edit, '할 날짜').isVisible(), true);
  assert.match(await label(edit,'메모 (선택)').inputValue(), /처음 입력한 메모/);
  await label(edit, '할 날짜').fill(nextDay);
  await write(mobile, planner + '/tasks/' + previous.id, 'PUT', {
    title: previous.title, plannedDate: previous.plannedDate, dueAt: previous.dueAt,
    memo: '다른 세션에 저장된 메모', isCompleted: true, expectedVersion: previous.version,
  }, 200);
  await button(edit, '저장').click();
  await edit.getByRole('alert').filter({ hasText: '최신 값' }).waitFor();
  await edit.getByText('메모 다른 세션에 저장된 메모', { exact: true }).waitFor();
  assert.equal(await label(edit, '할 날짜').inputValue(), nextDay);
  await wide.screenshot({ path: resolve(output, '42-conflict-desktop.png') });
  await button(edit, '내 변경 이어서 편집').click();
  assert.equal(await label(edit, '메모 (선택)').inputValue(), '다른 세션에 저장된 메모');
  const updated = wide.waitForResponse(response => response.request().method() === 'PUT'
    && response.url() === address + planner + '/tasks/' + previous.id);
  await button(edit, '저장').click();
  assert.equal((await updated).status(), 200);
  await edit.waitFor({ state: 'hidden' });
  await button(wide, '다음 날짜').click();
  await wide.waitForURL(address + today + '#date-' + nextDay);
  await article(wide, name).waitFor();
  await wide.getByText('예정된 일정이 없어요.', { exact: true }).waitFor();
  const moved = (await readDay(desktop, nextDay)).tasks[0];
  assert.equal(moved.dueAt, previous.dueAt);
  assert.equal(moved.completedAt, previous.completedAt);
  assert.equal(moved.memo, '다른 세션에 저장된 메모');
  await wide.goBack();
  await wide.waitForURL(address + today + '#date-' + firstDay);

  const narrow = mobile.tab;
  await narrow.goto(address + today);
  await selectDate(narrow, nextDay);
  await narrow.getByText('예정된 일정이 없어요.', { exact: true }).waitFor();
  await button(narrow, '이전 날짜').click();
  await narrow.waitForURL(address + today + '#date-' + firstDay);
  await button(narrow, '개인 약속 추가').click();
  const event = dialog(narrow, '개인 약속 추가');
  await label(event, '개인 약속 제목').fill('오전 산책');
  await label(event, '시작 시각').fill(firstDay + 'T09:30');
  await label(event, '종료 시각 (선택)').fill(firstDay + 'T10:00');
  await label(event, '시작 시각').fill(firstDay + 'T10:30');
  await event.getByRole('alert').filter({ hasText: '종료 시각은 시작 시각 이후' }).waitFor();
  assert.equal(await label(event, '종료 시각 (선택)').isVisible(), true);
  assert.equal(await button(event, '저장').isEnabled(), false);
  await label(event, '시작 시각').fill(firstDay + 'T09:30');
  await narrow.route(address + planner + '/events', route => route.fulfill({ status: 503, json: { code: 'SERVER_ERROR' } }), { times: 1 });
  await button(event, '저장').click();
  await event.getByRole('alert').waitFor();
  assert.equal(await label(event, '시작 시각').inputValue(), firstDay + 'T09:30');
  await button(event, '저장').click();
  await button(narrow, '오전 산책 편집').waitFor();
  const rows = narrow.getByRole('region', { name: '선택한 날짜 일정' }).getByRole('listitem');
  const texts = await rows.allTextContents();
  assert.equal(texts.length, 2);
  assert.match(texts[0], /개인 약속.*오전 산책/);
  assert.match(texts[1], /팀 회차.*오후 일정/);
  await narrow.screenshot({ path: resolve(output, '42-planner-mobile.png') });
  const otherDay = await readDay(other, firstDay);
  assert.deepEqual(otherDay.events, []);
  assert.deepEqual(otherDay.tasks, []);
  assert.equal(otherDay.meetings.length, 1);

  await button(narrow, '오전 산책 편집').click();
  const revise = dialog(narrow, '개인 약속 편집');
  await label(revise, '개인 약속 제목').fill('오전 걷기');
  await button(revise, '저장').click();
  await button(narrow, '오전 걷기 편집').click();
  await button(revise, '삭제').click();
  const removeEvent = dialog(narrow, '개인 약속 삭제');
  await button(removeEvent, '삭제 확정').click();
  await removeEvent.waitFor({ state: 'hidden' });
  await narrow.getByText('개인 약속을 삭제했어요.', { exact: true }).waitFor();
  await button(narrow, '오전 걷기 편집').waitFor({ state: 'hidden' });
  assert.deepEqual((await readDay(mobile, firstDay)).events, []);
  await button(wide, name + ' 편집').click();
  await button(edit, '삭제').click();
  const removeTask = dialog(wide, '할 일 삭제');
  await button(removeTask, '삭제 확정').click();
  await removeTask.waitFor({ state: 'hidden' });
  await wide.getByText('할 일을 삭제했어요.', { exact: true }).waitFor();
  await article(wide, name).waitFor({ state: 'hidden' });
  assert.deepEqual((await readDay(desktop, nextDay)).tasks, []);
  for (let i = 1; i <= 22; i++) {
    await write(desktop, planner + '/tasks', 'POST', {
      title: '날짜 미정 작업 ' + i, plannedDate: null, dueAt: null, memo: null,
    }, 201, true);
  }
  await wide.goto(address + today);
  const list = wide.getByRole('region', { name: '날짜 미정 할 일', exact: true });
  const more = button(list, '날짜 미정 할 일 더 보기');
  await more.waitFor();
  assert.equal(await list.getByRole('article').count(), 20);
  await more.scrollIntoViewIfNeeded();
  await wide.screenshot({ path: resolve(output, '71-unplanned-page.png') });
  const initial = await (await mobile.tab.request.get(address + '/api/today?pagedUnplanned=true')).json();
  const [changed] = initial.unplannedTasks;
  const last = initial.unplannedTasks.at(-1);
  await write(mobile, planner + '/tasks/' + last.id + '?expectedVersion=' + last.version, 'DELETE', undefined, 204);
  await write(mobile, planner + '/tasks/' + changed.id, 'PUT', {
    title: changed.title, memo: null, dueAt: null, plannedDate: null, isCompleted: true, expectedVersion: changed.version,
  }, 200);
  await more.click();
  await list.getByRole('heading', { name: '날짜 미정 작업 22', exact: true }).waitFor();
  await more.waitFor({ state: 'hidden' });
  // Keyset pagination can deliver the changed item twice. Display it once, and refresh to drop the deletion.
  assert.equal(await list.getByRole('heading', { name: changed.title, exact: true }).count(), 1);
  await wide.reload();
  await more.click();
  await more.waitFor({ state: 'hidden' });
  const canonical = await (await desktop.tab.request.get(address + '/api/today')).json();
  assert.equal(canonical.unplannedTasks.length, 21);
  assert.equal(await list.getByRole('article').count(), 21);
  for (const task of canonical.unplannedTasks)
    assert.equal(await list.getByRole('heading', { name: task.title, exact: true }).count(), 1);
  console.log('PASS E29 concurrent deletion, completion and refetch of 21 unique unplanned items');
  console.log('PASS AT-16 desktop/mobile dates, private schedule ordering, task progress, edits, deletes and save recovery');
}
