import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';

const midnight = Date.parse('2028-02-28T15:00:00Z');
const labels = new Map([[-86400, 'issue'], [-2, 'before'], [0, 'exact'], [2, 'after']]);
const button = (scope, name) => scope.getByRole('button', { name, exact: true });

export async function exerciseClocks({ page, signIn, address, oidc }) {
  const [owner, member] = await Promise.all(['repeat-a', 'repeat-b'].map(async account => {
    const tab = await page({ width: 1440, height: 1000 });
    await tab.goto(address + '/teams');
    await signIn(tab, account);
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    return tab;
  }));
  async function setServer(seconds) {
    const url = new URL('/browser-fixture/clock?day=' + labels.get(seconds), oidc);
    const sample = await (await fetch(url, { method: 'POST' })).json();
    assert.equal(Date.parse(sample.app), midnight + seconds * 1000);
    return sample;
  }

  // Network calls originate in the page with its clock set, including CSRF acquisition.
  async function api(tab, path, expected, data, key) {
    const result = await tab.evaluate(async ({ path, data, key }) => {
      const headers = {};
      if (data !== undefined) {
        headers['X-CSRF-TOKEN'] = (await (await fetch('/api/csrf')).json()).token;
        headers['Content-Type'] = 'application/json';
        if (key) headers['Idempotency-Key'] = key;
      }
      const response = await fetch(path, data === undefined ? {} : {
        method: 'POST', headers, body: JSON.stringify(data),
      });
      return { status: response.status, body: await response.json() };
    }, { path, data, key });
    assert.equal(result.status, expected, path);
    return result.body;
  }

  const offsets = [-2, 0, 2];
  const grid = offsets.flatMap(server => offsets.map(browser => [server, browser]));
  for (const [order, rows] of [['ascending', grid], ['descending', grid.toReversed()]]) {
    for (const [server, browser] of rows) {
      for (const tab of [owner, member]) {
        await tab.clock.setFixedTime(new Date(midnight + browser * 1000));
        assert.equal(await tab.evaluate(() => Date.now()), midnight + browser * 1000);
      }
      await setServer(-86400);
      const team = await api(owner, '/api/teams', 201, { name: '시각 경계' }, randomUUID());
      const path = '/api/teams/' + team.id;
      const link = await api(owner, path + '/invitations', 201, {});
      assert.equal(Date.parse(link.expiresAt), midnight);
      const token = new URLSearchParams(new URL(link.inviteUrl).hash.slice(1)).get('token');

      const sample = await setServer(server);
      const me = await api(owner, '/api/me', 200);
      assert.equal(me.today, server < 0 ? '2028-02-28' : '2028-02-29');
      assert.equal((await api(owner, '/api/today', 200)).date, me.today);
      assert.equal((await api(owner, '/api/planner/days/2028-02-29', 200)).date, '2028-02-29');
      const accepted = server < 0;
      assert.equal((await api(owner, path, 200)).activeInvitationId, accepted ? link.id : null);
      for (let n = 0; n < 2; n++)
        await api(member, '/api/invitations/accept', accepted ? 200 : 410, { token });
      await api(member, path, accepted ? 200 : 404);
      assert.equal((await api(owner, path, 200)).members.length, accepted ? 2 : 1);

      const notices = path + '/notices';
      await owner.goto(address + '/teams/' + team.id + '#team-notices');
      await button(owner, '팀 공지 작성').click();
      assert.equal(await owner.locator('time[title="오늘 · 서울 기준"]').getAttribute('datetime'), me.today);
      const form = owner.getByRole('form', { name: '팀 공지 작성' });
      await form.getByLabel('공지 제목').fill('경계');
      await form.getByLabel('공지 내용').fill('시각');
      await form.getByLabel('받는 사람').selectOption('TEAM');
      await form.getByLabel('발송 시점').selectOption('later');
      await form.getByLabel('예약 시간 (서울 기준)').fill('2028-02-29T00:00');
      await button(form, '발송 내용 확인').click();
      async function reserve(expected) {
        const received = owner.waitForResponse(r => new URL(r.url()).pathname === notices && r.request().method() === 'POST');
        await button(owner.getByRole('dialog'), '공지 예약').click();
        const response = await received;
        assert.equal(response.status(), expected);
        return response;
      }
      const response = await reserve(accepted ? 202 : 400);
      const request = response.request();
      assert.equal(Date.parse(request.postDataJSON().deliverAt), midnight);
      if (accepted) {
        const sent = await response.json();
        const retry = await api(owner, notices, 202, request.postDataJSON(), request.headers()['idempotency-key']);
        assert.equal(retry.id, sent.id);
      } else {
        assert.equal((await response.json()).code, 'VALIDATION_FAILED');
        await form.getByText('예약 시간을 서버의 현재 시각보다 늦게 설정하고 입력값을 확인해 주세요.').waitFor();
        assert.equal(await form.getByLabel('공지 제목').inputValue(), '경계');
        assert.equal(await form.getByLabel('공지 내용').inputValue(), '시각');
        assert.equal(await form.getByLabel('받는 사람').inputValue(), 'TEAM');
        assert.equal(await form.getByLabel('예약 시간 (서울 기준)').inputValue(), '2028-02-29T00:00');
      }
      const history = (await api(owner, notices, 200)).items;
      assert.equal(history.length, accepted ? 1 : 0);
      if (history.length) assert.equal(history[0].status, 'PENDING');
      if (!accepted && browser === 0) {
        await form.getByLabel('예약 시간 (서울 기준)').fill('2028-02-29T00:01');
        await button(form, '발송 내용 확인').click();
        const corrected = await reserve(202);
        assert.equal(Date.parse((await corrected.json()).deliverAt), midnight + 60000);
        assert.equal((await api(owner, notices, 200)).items.length, 1);
      }
      console.log('CLOCK_GRID', order, server, browser, me.today, history.length, JSON.stringify(sample));
    }
  }
}
