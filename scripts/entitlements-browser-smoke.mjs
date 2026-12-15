import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

export async function exerciseEntitlements({ page, signIn, address, oidc, output }) {
  const lead = await page({ width: 390, height: 844 });
  const ops = await page({ width: 1440, height: 900 });
  await Promise.all([lead.goto(address + '/teams'), ops.goto(address + '/teams')]);
  await Promise.all([signIn(lead, 'repeat-a'), signIn(ops, 'repeat-d')]);
  await Promise.all([lead, ops].map(tab => tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor()));
  const token = (await (await lead.request.get(address + '/api/csrf')).json()).token;
  const created = await lead.request.post(address + '/api/teams', {
    headers: { 'X-CSRF-TOKEN': token, 'Idempotency-Key': randomUUID() }, data: { name: '이용 범위 검증 팀' },
  });
  assert.equal(created.status(), 201);
  const team = await created.json();
  const leaderUrl = address + '/teams/' + team.id;
  const operator = await (await ops.request.get(address + '/api/me')).json();
  const fixture = await fetch(new URL('/browser-fixture/support', oidc), {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ teamId: team.id, operatorId: operator.id }),
  });
  assert.equal(fixture.status, 200);

  await ops.goto(address + '/operations');
  const scoped = ops.waitForResponse(response => response.url().endsWith('/api/operator/entitlements'));
  await ops.getByRole('button', { name: '팀 이용 범위', exact: true }).click();
  const scope = await scoped;
  assert.equal(scope.status(), 200);
  assert.deepEqual((await scope.json()).items, [{ teamId: team.id, name: team.name }]);
  await ops.getByLabel('담당 팀', { exact: true }).selectOption(team.id);
  await ops.getByLabel('이용 등급', { exact: true }).selectOption('PAID');
  await ops.getByLabel('팀과 합의한 사용 지표 수집', { exact: true }).check();
  const save = ops.getByRole('button', { name: '이용 범위 저장' });
  await save.click();
  await ops.getByRole('status').filter({ hasText: '팀 이용 범위를 저장했어요.' }).waitFor();

  await lead.goto(leaderUrl);
  await lead.getByRole('heading', { name: '팀 변경 이력', exact: true }).waitFor();
  await lead.getByText('이용 범위 변경 · 유료', { exact: true }).waitFor();
  await lead.goto(address + '/today');
  await lead.waitForFunction(() => Object.keys(localStorage).some(key => key.startsWith('shareroom.today-visited.')));
  await lead.goto(leaderUrl);
  const recorded = lead.waitForResponse(response => response.url().endsWith('/api/usage/events')
    && response.request().method() === 'POST');
  await lead.goto(address + '/today');
  assert.equal((await recorded).status(), 204);
  await ops.getByRole('button', { name: '지표 조회' }).click();
  await ops.getByText(/오늘 화면 재방문/).waitFor();
  await ops.screenshot({ path: resolve(output, '52-operator-desktop.png'), fullPage: true });

  await ops.getByLabel('만료 시각 (서울 기준)', { exact: true }).fill('2000-01-01T00:00');
  await save.click();
  await ops.getByText('무료 · 유료 이용 기간 만료', { exact: true }).waitFor();
  await lead.goto(leaderUrl);
  const expired = lead.getByText('무료 · 유료 이용 기간 만료', { exact: true });
  await expired.waitFor();
  await lead.getByText('현재 이용 범위에서는 자료 검색을 사용할 수 없어요.').waitFor();
  assert.equal(await lead.getByRole('heading', { name: '팀 변경 이력', exact: true }).count(), 0);
  assert.equal(await lead.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
  await expired.evaluate(node => node.scrollIntoView({ block: 'center' }));
  await lead.screenshot({ path: resolve(output, '52-leader-expiry-mobile.png') });
  const renewalDate = new Date(Date.now() + 30 * 86400000).toISOString().slice(0, 10);
  await ops.getByLabel('만료 시각 (서울 기준)', { exact: true }).fill(renewalDate + 'T18:00');
  await save.click();
  await ops.getByRole('status').filter({ hasText: '팀 이용 범위를 저장했어요.' }).waitFor();
  await lead.reload();
  await lead.getByRole('heading', { name: '팀 변경 이력', exact: true }).waitFor();
  const access = await (await lead.request.get(address + '/api/teams/' + team.id + '/entitlement')).json();
  assert.equal(access.plan, 'PAID');
  assert.equal(Date.parse(access.validUntil), Date.parse(renewalDate + 'T18:00:00+09:00'));
  await lead.screenshot({ path: resolve(output, '157-manual-renewal.png') });
  console.log('PASS expired plan renewed by scoped operator with exact Korea time');
  await Promise.all([lead.close(), ops.close()]);
  console.log('PASS scoped operator plan, consenting usage, paid expiry and mobile leader access');
}
