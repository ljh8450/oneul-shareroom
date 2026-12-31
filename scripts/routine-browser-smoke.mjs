import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const label = (scope, name) => scope.getByLabel(name, { exact: true });
const region = (scope, name) => scope.getByRole('region', { name, exact: true });
const dialog = (scope, name) => scope.getByRole('dialog', { name, exact: true });

function routineWrite(tab) {
  return tab.waitForResponse(response => response.request().method() === 'PATCH' && response.url().includes('/routine-entries/'));
}

async function holdResponse(tab, path) {
  let release;
  const hold = new Promise(resolve => { release = resolve; });
  let fetched;
  const committed = new Promise(resolve => { fetched = resolve; });
  await tab.route(path, async route => {
    const upstream = await route.fetch();
    fetched();
    await hold;
    await route.fulfill({ response: upstream });
  }, { times: 1 });
  return { committed, release };
}

export async function exerciseRoutines({ page, signIn, address, output }) {
  const [desktop, phone] = await Promise.all([1440, 390].map(async width => {
    const tab = await page({ width, height: width === 390 ? 844 : 900 });
    await tab.goto(address + '/teams');
    await signIn(tab, 'repeat-d');
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    return tab;
  }));
  const { token } = await (await desktop.request.get(address + '/api/csrf')).json();
  const { date } = await (await desktop.request.get(address + '/api/today')).json();
  const next = new Date(Date.parse(date + 'T12:00:00Z') + 86400000).toISOString().slice(0, 10);
  const taskName = '다음 날 이어갈 초안';
  const task = await desktop.request.post(address + '/api/planner/tasks', {
    headers: { 'X-CSRF-TOKEN': token, 'Idempotency-Key': randomUUID() },
    data: { title: taskName, plannedDate: date, dueAt: date + 'T21:00:00+09:00', memo: '다음 자료 확인' },
  });
  assert.equal(task.status(), 201);
  const original = await task.json();
  await desktop.goto(address + '/today');
  const routines = region(desktop, '반복 루틴');
  const reflections = region(desktop, '회고와 이월');
  const stats = region(desktop, '나의 주간 통계').getByRole('listitem').filter({ has: desktop.locator('time[datetime="' + date + '"]') });
  await button(routines, '예시 루틴 추가').click();
  await routines.getByText(/기본 생활 루틴.*저장했어요/).waitFor();
  await label(routines, '기본 루틴').selectOption({ label: '기본 생활 루틴' });
  await button(routines, '영어 읽기 완료 전환').click();
  const daily = routines.getByRole('listitem').filter({ hasText: '영어 읽기' });
  await daily.getByText('완료', { exact: true }).waitFor();
  await stats.getByLabel(/루틴 완료 1건/).waitFor();
  assert.equal(await label(daily, '오늘 분량').count(), 0);
  await button(daily, '기록 편집').click();
  await label(daily, '오늘 분량').fill('12쪽');
  await label(daily, '오늘 진행 메모').fill('다음은 13쪽부터');
  const memoSaved = routineWrite(desktop);
  await button(daily, '진행 저장').click();
  assert.equal((await memoSaved).status(), 200);
  await desktop.screenshot({ path: resolve(output, '43-routine-desktop.png') });

  await phone.goto(address + '/today');
  await phone.locator('.today-tools summary').click();
  await button(phone, '루틴').click();
  const mobileRoutine = region(phone, '반복 루틴');
  const mobileDaily = mobileRoutine.getByRole('listitem').filter({ hasText: '영어 읽기' });
  await mobileDaily.getByText('완료', { exact: true }).waitFor();
  await mobileDaily.getByText('다음은 13쪽부터', { exact: true }).waitFor();
  await button(mobileDaily, '기록 편집').click();
  assert.equal(await label(mobileDaily, '오늘 진행 메모').inputValue(), '다음은 13쪽부터');

  await label(mobileDaily, '오늘 진행 메모').fill('저장하지 않을 입력');
  await button(mobileDaily, '취소').click();
  await mobileDaily.getByText('다음은 13쪽부터', { exact: true }).waitFor();
  await button(mobileDaily, '기록 편집').click();
  await button(daily, '기록 편집').click();
  const updatedMemo = '다른 기기에서 다시 읽은 기록';
  await label(mobileDaily, '오늘 진행 메모').fill(updatedMemo);
  const remoteSave = routineWrite(phone);
  await button(mobileDaily, '진행 저장').click();
  assert.equal((await remoteSave).status(), 200);
  await desktop.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  const memoInputId = await label(daily, '오늘 진행 메모').getAttribute('id');
  await desktop.waitForFunction(({ id, memo }) => document.getElementById(id)?.value === memo,
    { id: memoInputId, memo: updatedMemo });

  const routineResponse = await holdResponse(desktop, '**/api/planner/days/*/routine-entries/*');
  const quantity = label(daily, '오늘 분량');
  await quantity.fill('13쪽');
  const partialSave = routineWrite(desktop);
  await button(daily, '진행 저장').click();
  await routineResponse.committed;
  await quantity.fill('14쪽');
  routineResponse.release();
  const partial = await partialSave;
  assert.equal(partial.status(), 200);
  assert.deepEqual(Object.keys(partial.request().postDataJSON()).sort(), ['expectedVersion', 'quantity']);
  assert.equal((await partial.json()).progressMemo, updatedMemo);
  await desktop.waitForFunction(id => !document.getElementById(id)?.closest('form')?.querySelector('button')?.disabled,
    await quantity.getAttribute('id'));
  assert.equal(await quantity.inputValue(), '14쪽');
  assert.equal(await label(daily, '오늘 진행 메모').inputValue(), updatedMemo);
  const focus = region(phone, '집중 타이머');
  await button(focus, '집중 설정').click();
  await focus.getByText('25:00', { exact: true }).waitFor();
  await button(focus, '집중 설정').click();
  await button(focus, '집중 시작').click();
  await phone.waitForFunction(() => document.querySelector('[role="timer"]')?.textContent.startsWith('24:'));
  await phone.reload();
  await button(focus, '집중 중지').waitFor();
  assert.match(await focus.getByRole('timer').innerText(), /^24:/);
  const peer = region(desktop, '집중 타이머');
  await peer.scrollIntoViewIfNeeded();
  await desktop.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await button(peer, '일시정지').waitFor();
  assert.match(await peer.getByRole('timer').innerText(), /^24:/);
  await phone.screenshot({ path: resolve(output, '43-focus-mobile.png') });
  await button(focus, '집중 중지').click();
  await button(dialog(phone, '집중을 마칠까요?'), '기록하고 종료').click();
  await button(focus, '집중 시작').waitFor();
  await button(focus, '집중 설정').click();
  await focus.getByText('25:00', { exact: true }).waitFor();
  await desktop.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await button(peer, '집중 시작').waitFor();

  await label(reflections, '회고 메모').fill('초안만 내일 이어서 검토');
  const fresh = '같은 화면에서 추가한 이월 후보';
  const renamed = '이월 후보 제목 수정';
  await button(desktop, '할 일 추가').click();
  const create = dialog(desktop, '할 일 추가');
  await label(create, '할 일 제목').fill(fresh);
  await button(create, '저장').click();
  await label(reflections, fresh).check();
  await button(desktop, fresh + ' 편집').click();
  const editor = dialog(desktop, '할 일 편집');
  await label(editor, '할 일 제목').fill(renamed);
  await button(editor, '저장').click();
  await label(reflections, renamed).waitFor();
  assert.equal(await label(reflections, renamed).isChecked(), false);
  await button(reflections, '변경된 선택 해제').click();
  assert.equal(await label(reflections, '회고 메모').inputValue(), '초안만 내일 이어서 검토');

  const taskRow = desktop.getByRole('article', { name: renamed, exact: true });
  const complete = taskRow.getByRole('checkbox', { name: '완료' });
  await complete.click();
  await label(reflections, renamed).waitFor({ state: 'hidden' });
  await stats.getByLabel(/할 일 완료 1건/).waitFor();
  await complete.click();
  await label(reflections, renamed).waitFor();
  await button(desktop, renamed + ' 편집').click();
  await button(editor, '삭제').click();
  await button(dialog(desktop, '할 일 삭제'), '삭제 확정').click();
  await taskRow.waitFor({ state: 'hidden' });
  await label(reflections, renamed).waitFor({ state: 'hidden' });
  await label(reflections, taskName).check();
  await button(reflections, '회고 저장하고 1개 옮기기').scrollIntoViewIfNeeded();
  await desktop.screenshot({ path: resolve(output, '43-reflection-desktop.png') });
  const reflectionUrl = address + '/api/planner/reflections/' + date;
  const reflectionResponse = await holdResponse(desktop, reflectionUrl);
  const reflectionSaved = desktop.waitForResponse(response => response.url() === reflectionUrl && response.request().method() === 'PUT');
  await button(reflections, '회고 저장하고 1개 옮기기').click();
  await reflectionResponse.committed;
  const laterNote = '첫 저장 응답을 기다리며 덧붙인 메모';
  const laterDate = new Date(Date.parse(next + 'T12:00:00Z') + 86400000).toISOString().slice(0, 10);
  await label(reflections, '회고 메모').fill(laterNote);
  await label(reflections, '이월 날짜').fill(laterDate);
  reflectionResponse.release();
  const firstReflection = await reflectionSaved;
  assert.equal(firstReflection.status(), 200);
  const firstValues = await firstReflection.json();
  assert.equal(firstValues.note, '초안만 내일 이어서 검토');
  assert.equal(firstValues.targetDate, next);
  await reflections.getByText('회고를 저장했어요.', { exact: true }).waitFor();
  assert.equal(await label(reflections, '회고 메모').inputValue(), laterNote);
  assert.equal(await label(reflections, '이월 날짜').inputValue(), laterDate);
  assert.equal(await label(reflections, taskName).count(), 0);
  const newerSaved = desktop.waitForResponse(response => response.url() === reflectionUrl && response.request().method() === 'PUT');
  await button(reflections, '회고 저장').click();
  const newer = await newerSaved;
  assert.equal(newer.status(), 200);
  const newerValues = await newer.json();
  assert.equal(newerValues.note, laterNote);
  assert.equal(newerValues.targetDate, laterDate);
  const moved = await (await desktop.request.get(address + '/api/planner/tasks/' + original.id)).json();
  assert.equal(moved.id, original.id);
  assert.equal(moved.plannedDate, next);
  assert.equal(moved.dueAt, original.dueAt);
  assert.equal(moved.memo, original.memo);
  await button(desktop, '다음 날짜').click();
  await desktop.getByRole('article', { name: taskName }).waitFor();
  console.log('PASS AT-17 routine snapshots across desktop/mobile, AT-18 reflection and AT-19 timer reload');
  console.log('PASS PR #60 reflection refreshes after same-page writes and routine progress keeps remote and post-submit edits');
  console.log('PASS PR #60 reflection keeps note and target-date edits entered while the prior save is pending');
}
