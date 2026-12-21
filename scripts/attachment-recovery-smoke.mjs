import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

export async function exerciseAttachmentRecovery({ page, signIn, address, output }) {
  const tab = await page({ width: 390, height: 844 });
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
    await button('파일 첨부').click();
    await files.getByLabel('첨부할 파일', { exact: true }).setInputFiles(payload);
  }
  async function submit() {
    const sent = tab.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/files');
    await button('업로드').click();
    return sent;
  }
  await tab.goto(address + '/teams/' + team.id + '/meetings/' + meeting.id);
  await select();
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
  const first = lost.request().headers()['idempotency-key'];
  assert.ok(first);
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
  await button('파일 첨부').click();
  await files.getByLabel('첨부할 파일', { exact: true }).setInputFiles(payload);
  const repeat = await submit();
  assert.equal(repeat.status(), 201);
  assert.notEqual(repeat.request().headers()['idempotency-key'], first);
  assert.notEqual((await repeat.json()).id, saved.id);
  assert.equal((await allFiles()).length, 2);
  console.log('PASS lost attachment response, reload and reselection reused the id, intentional repeat created one new file');
}
