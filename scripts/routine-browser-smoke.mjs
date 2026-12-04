import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const label = (scope, name) => scope.getByLabel(name, { exact: true });
const region = (scope, name) => scope.getByRole('region', { name, exact: true });

export async function exerciseRoutines({ page, signIn, address, output }) {
  const [desktop, phone] = await Promise.all([1440, 390].map(async width => {
    const tab = await page({ width, height: width === 390 ? 844 : 900 });
    await tab.goto(address);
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
  await button(routines, '예시 루틴 추가').click();
  await routines.getByText(/기본 생활 루틴.*저장했어요/).waitFor();
  await label(routines, '기본 루틴').selectOption({ label: '기본 생활 루틴' });
  await button(routines, '영어 읽기 완료 전환').click();
  const daily = routines.getByRole('listitem').filter({ hasText: '영어 읽기' });
  await daily.getByText('완료', { exact: true }).waitFor();
  await label(daily, '오늘 분량').fill('12쪽');
  await label(daily, '오늘 진행 메모').fill('다음은 13쪽부터');
  const memoSaved = desktop.waitForResponse(response => response.request().method() === 'PATCH'
    && response.url().includes('/routine-entries/'));
  await button(daily, '진행 저장').click();
  assert.equal((await memoSaved).status(), 200);
  await desktop.screenshot({ path: resolve(output, '43-routine-desktop.png') });

  await phone.goto(address + '/today');
  const mobileRoutine = region(phone, '반복 루틴');
  const mobileDaily = mobileRoutine.getByRole('listitem').filter({ hasText: '영어 읽기' });
  await mobileDaily.getByText('완료', { exact: true }).waitFor();
  assert.equal(await label(mobileDaily, '오늘 진행 메모').inputValue(), '다음은 13쪽부터');
  const focus = region(phone, '집중 타이머');
  await focus.getByText('25:00', { exact: true }).waitFor();
  await button(focus, '집중 시작').click();
  await phone.waitForFunction(() => document.querySelector('[role="timer"]')?.textContent.startsWith('24:'));
  await phone.reload();
  await button(focus, '집중 중지').waitFor();
  assert.match(await focus.getByRole('timer').innerText(), /^24:/);
  assert.equal(await region(desktop, '집중 타이머').getByRole('timer').innerText(), '25:00');
  await phone.screenshot({ path: resolve(output, '43-focus-mobile.png') });
  await button(focus, '집중 중지').click();
  await focus.getByText('25:00', { exact: true }).waitFor();

  const reflections = region(desktop, '회고와 이월');
  await label(reflections, '회고 메모').fill('초안만 내일 이어서 검토');
  await label(reflections, taskName).check();
  await button(reflections, '회고와 이월 저장').scrollIntoViewIfNeeded();
  await desktop.screenshot({ path: resolve(output, '43-reflection-desktop.png') });
  await button(reflections, '회고와 이월 저장').click();
  await reflections.getByText('회고를 저장했어요.', { exact: true }).waitFor();
  assert.equal(await label(reflections, taskName).count(), 0);
  const moved = await (await desktop.request.get(address + '/api/planner/tasks/' + original.id)).json();
  assert.equal(moved.id, original.id);
  assert.equal(moved.plannedDate, next);
  assert.equal(moved.dueAt, original.dueAt);
  assert.equal(moved.memo, original.memo);
  await button(desktop, '다음 날짜').click();
  await desktop.getByRole('article', { name: taskName }).waitFor();
  console.log('PASS AT-17 routine snapshots across desktop/mobile, AT-18 reflection and AT-19 timer reload');
}
