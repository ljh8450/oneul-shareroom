import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

export async function exerciseAttachmentRecovery({ page, signIn, address, output }) {
  const tab = await page({ width: 390, height: 844 });
  await tab.context().route(url => url.hostname !== '127.0.0.1', route => route.abort());
  await tab.goto(address + '/teams');
  await signIn(tab, 'repeat-a');
  await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
  const { token } = await (await tab.request.get(address + '/api/csrf')).json();
  async function create(path, data) {
    const response = await tab.request.post(address + path, {
      headers: { 'X-CSRF-TOKEN': token, 'Idempotency-Key': randomUUID() }, data,
    });
    assert.equal(response.status(), 201);
    return response.json();
  }
  const team = await create('/api/teams', { name: '자료 재진입' });
  const meeting = await create('/api/teams/' + team.id + '/meetings', {
    title: '파일 저장 확인', startsAt: null, callUrl: null, preparations: [],
  });
  const view = tab.getByRole('group', { name: '회차 보기', exact: true });
  const files = tab.getByRole('region', { name: '회차 첨부', exact: true });
  const button = name => files.getByRole('button', { name, exact: true });
  const payload = { name: '검토자료.txt', mimeType: 'text/plain', buffer: Buffer.from('비공개 모의 문서') };
  const url = address + '/api/files';
  const allFiles = async () => (await (await tab.request.get(url + '?meetingId=' + meeting.id)).json()).items;
  async function select() {
    await view.getByRole('button', { name: /^자료( 바로가기)?$/ }).click();
    await view.getByRole('button', { name: /^첨부( 바로가기)?$/ }).click();
    await choose(payload);
  }
  async function choose(file) {
    await button('파일 첨부').click();
    await files.getByLabel('첨부할 파일', { exact: true }).setInputFiles(file);
  }
  async function submit() {
    const sent = tab.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/files');
    await button('업로드').click();
    return sent;
  }
  await tab.goto(address + '/teams/' + team.id + '/meetings/' + meeting.id);
  await select();
  async function loseResponse() {
    let saved;
    await tab.route(url, async route => {
      const accepted = await route.fetch();
      assert.equal(accepted.status(), 201);
      saved = await accepted.json();
      await route.fulfill({ status: 502, json: { code: 'SERVER_ERROR' } });
    }, { times: 1 });
    const lost = await submit();
    assert.equal(lost.status(), 502);
    await button('다시 올리기').waitFor();
    const key = lost.request().headers()['idempotency-key'];
    assert.ok(key);
    return { saved, key };
  }
  const { saved, key: first } = await loseResponse();
  const pending = await tab.evaluate(() => Object.entries(sessionStorage).filter(([key]) => key.startsWith('oneul.pending.')));
  assert.equal(pending.length, 1);
  assert.doesNotMatch(JSON.stringify(pending), /검토자료|비공개|문서/);
  await tab.reload();
  await select();
  const replay = await submit();
  assert.equal(replay.status(), 200);
  assert.equal(replay.request().headers()['idempotency-key'], first);
  assert.equal((await replay.json()).id, saved.id);
  await files.getByText('파일을 첨부했어요.', { exact: true }).waitFor();
  assert.deepEqual((await allFiles()).map(row => row.id), [saved.id]);
  await files.screenshot({ path: resolve(output, 'attachment-recovered.png') });
  await choose(payload);
  const repeat = await submit();
  assert.equal(repeat.status(), 201);
  assert.notEqual(repeat.request().headers()['idempotency-key'], first);
  assert.notEqual((await repeat.json()).id, saved.id);
  assert.equal((await allFiles()).length, 2);
  console.log('PASS lost attachment response, reload and reselection reused the id, intentional repeat created one new file');

  const revoked = { ...payload, name: '철회한자료.txt' };
  const uploads = [];
  tab.on('request', request => {
    if (request.url() === url && request.method() === 'POST') uploads.push(request.headers()['idempotency-key']);
  });
  await choose(revoked);
  const previous = await loseResponse();
  await button('닫기').click();
  await button('첨부 새로고침').click();
  await button(revoked.name + ' 첨부 철회').click();
  await tab.getByRole('dialog', { name: '이 첨부를 철회할까요?' })
    .getByRole('button', { name: '첨부 철회', exact: true }).click();
  await files.getByText('첨부를 철회했어요.', { exact: true }).waitFor();
  assert.equal((await tab.request.get(url + '/' + previous.saved.id + '/content')).status(), 404);
  await choose(revoked);
  const missing = await submit();
  assert.equal(missing.status(), 404);
  assert.equal((await missing.json()).code, 'NOT_FOUND');
  assert.equal(missing.request().headers()['idempotency-key'], previous.key);
  await files.getByRole('alert').waitFor();
  await files.getByText(/이전 첨부를 확인할 수 없어 재시도를 중단했어요/).waitFor();
  assert.equal(await button('업로드').isDisabled(), true);
  assert.equal((await allFiles()).length, 2);
  assert.equal(uploads.length, 2);
  await button('닫기').click();
  await choose(revoked);
  const fresh = await submit();
  console.log('revoked replay=404 explicit reselection=' + fresh.status() +
    ' new_key=' + (fresh.request().headers()['idempotency-key'] !== previous.key));
  assert.equal(fresh.status(), 201);
  assert.notEqual(fresh.request().headers()['idempotency-key'], previous.key);
  assert.notEqual((await fresh.json()).id, previous.saved.id);
  assert.equal(uploads.length, 3);
  const current = await allFiles();
  assert.equal(current.length, 3);
  assert.equal(current.filter(file => file.name === revoked.name).length, 1);
  assert.equal((await tab.request.get(url + '/' + previous.saved.id + '/content')).status(), 404);
  console.log('PASS revoked replay stops after 404, explicit new upload created one visible file, old link stays closed');

  const protectedFile = { ...payload, name: '권한확인자료.txt' };
  await choose(protectedFile);
  const ambiguous = await loseResponse();
  await button('닫기').click();
  await choose(protectedFile);
  await tab.route(url, route => route.fulfill({ status: 403, json: { code: 'FORBIDDEN' } }), { times: 1 });
  const denied = await submit();
  assert.equal(denied.status(), 403);
  assert.equal(denied.request().headers()['idempotency-key'], ambiguous.key);
  await files.getByRole('alert').filter({ hasText: '권한이 없어요' }).waitFor();
  assert.equal(uploads.length, 5);
  await button('닫기').click();
  await choose(protectedFile);
  const authorized = await submit();
  assert.equal(authorized.status(), 200);
  assert.equal(authorized.request().headers()['idempotency-key'], ambiguous.key);
  assert.equal((await authorized.json()).id, ambiguous.saved.id);
  assert.equal(uploads.length, 6);
  assert.equal((await allFiles()).filter(file => file.name === protectedFile.name).length, 1);
  console.log('PASS injected 403 preserved the original key without resending, explicit retry returned the original file');
}
