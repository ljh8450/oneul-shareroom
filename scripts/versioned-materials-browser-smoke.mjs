import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const field = (scope, name) => scope.getByLabel(name, { exact: true });
const region = (scope, name) => scope.getByRole('region', { name, exact: true });
const status = (scope, text) => scope.getByRole('status').filter({ hasText: text });

export async function exerciseVersionedMaterials({ page, signIn, address, output }) {
  const [leader, member] = await Promise.all(['repeat-a', 'repeat-c'].map(async (account, index) => {
    const tab = await page(index ? { width: 390, height: 844 } : { width: 1440, height: 900 });
    await tab.goto(address + '/teams');
    await signIn(tab, account);
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    return tab;
  }));

  async function write(tab, path, data, expected, keyed = false) {
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    const headers = { 'X-CSRF-TOKEN': token };
    if (keyed) headers['Idempotency-Key'] = randomUUID();
    const response = await tab.request.post(address + path, { data, headers });
    assert.equal(response.status(), expected, path);
    return response.json();
  }

  const team = await write(leader, '/api/teams', { name: '자료 버전 검증 팀' }, 201, true);
  const teamApi = '/api/teams/' + team.id;
  const teamUrl = address + teamApi.slice('/api'.length);
  const invitation = await write(leader, teamApi + '/invitations', undefined, 201);
  const token = new URLSearchParams(new URL(invitation.inviteUrl).hash.slice(1)).get('token');
  await write(member, '/api/invitations/accept', { token }, 200);
  const meetingFields = { startsAt: null, callUrl: null, preparations: [] };
  const old = await write(leader, teamApi + '/meetings', { title: '이전 자료 검토', ...meetingFields }, 201);
  const meetingApi = teamApi + '/meetings/' + old.id;
  const oldUrl = address + meetingApi.slice('/api'.length);

  await leader.goto(teamUrl);
  await button(leader, '전체 펼쳐 보기').click();
  const templates = region(leader, '팀 양식');
  await button(templates, '양식 만들기').click();
  await field(templates, '양식 제목').fill('자료 검토 회고');
  await field(templates, '양식 종류').selectOption('REFLECTION');
  await field(templates, '양식 본문').fill('이전 회차 원문 회고');
  await button(templates, '양식 저장').click();
  await status(templates, '양식 v1을 저장했어요.').waitFor();

  async function selectTemplate(tab, version) {
    const selection = region(tab, '회차 양식');
    await button(selection, '팀 양식 선택').click();
    await button(selection, '자료 검토 회고 · 최신 v' + version).click();
    await button(selection, '자료 검토 회고 v' + version + ' 회차에 연결').click();
    await status(selection, '을 회차에 연결했어요.').waitFor();
  }

  await leader.goto(oldUrl);
  await selectTemplate(leader, 1);
  await member.goto(oldUrl);
  const attachments = region(member, '회차 첨부');
  await button(attachments, '파일 첨부').click();
  const upload = field(attachments, '첨부할 파일');
  await upload.setInputFiles({ name: '검토자료.png', mimeType: 'image/png', buffer: Buffer.from('이미지가 아닌 내용') });
  await button(attachments, '업로드').click();
  await attachments.getByRole('alert').filter({ hasText: '파일 형식을 확인해 주세요.' }).waitFor();
  await upload.setInputFiles({ name: '검토자료.txt', mimeType: 'text/plain', buffer: Buffer.from('이전 회차 원본 v1') });
  await button(attachments, '업로드').click();
  await status(attachments, '파일을 첨부했어요.').waitFor();
  const oldFiles = await (await member.request.get(address + '/api/files?meetingId=' + old.id)).json();
  assert.equal(oldFiles.items.length, 1);

  const done = await write(leader, meetingApi + '/finalize', {
    expectedVersion: 1, summary: '자료를 이어 검토한다.',
    nextMeeting: { title: '새 자료 검토', ...meetingFields, materialIds: [] },
  }, 201, true);
  const newUrl = teamUrl + '/meetings/' + done.nextMeeting.id;

  await leader.goto(teamUrl);
  await button(leader, '전체 펼쳐 보기').click();
  await button(templates, '자료 검토 회고 버전 보기').click();
  await button(templates, '새 버전 편집').click();
  await field(templates, '양식 본문').fill('새 회차 원문 회고');
  await button(templates, '새 버전 저장').click();
  await status(templates, '새 버전을 저장했어요.').waitFor();
  const teamFiles = region(leader, '팀 파일');
  await button(teamFiles, '검토자료.txt 새 버전 올리기').click();
  await field(teamFiles, '첨부할 파일').setInputFiles({
    name: '검토자료.txt', mimeType: 'text/plain', buffer: Buffer.from('새 회차 원본 v2'),
  });
  await button(teamFiles, '업로드').click();
  await status(teamFiles, '팀 파일에 저장했어요.').waitFor();
  await leader.goto(newUrl);
  await selectTemplate(leader, 2);
  const newFiles = region(leader, '회차 첨부');
  await button(newFiles, '팀 파일 가져오기').click();
  await button(newFiles, '검토자료.txt v2 첨부').click();
  await status(newFiles, '선택한 파일 버전을 회차에 첨부했어요.').waitFor();

  await member.reload();
  const pastTemplate = region(member, '회차 양식');
  await pastTemplate.getByText('자료 검토 회고 · v1', { exact: true }).click();
  await pastTemplate.getByText('이전 회차 원문 회고', { exact: true }).waitFor();
  assert.equal(await pastTemplate.getByText('자료 검토 회고 · v2', { exact: true }).count(), 0);
  const downloadEvent = member.waitForEvent('download');
  await button(attachments, '검토자료.txt 내려받기').click();
  const download = await downloadEvent;
  assert.equal(download.suggestedFilename(), '검토자료.txt');
  assert.equal(await readFile(await download.path(), 'utf8'), '이전 회차 원본 v1');
  await attachments.getByText(new RegExp(Buffer.byteLength('이전 회차 원본 v1') + ' B')).waitFor();
  await member.screenshot({ path: resolve(output, '46-old-version-mobile.png'), fullPage: true });

  await leader.goto(teamUrl);
  await button(leader, '전체 펼쳐 보기').click();
  const search = region(leader, '팀 자료 검색');
  await field(search, '검색어').fill('자료 검토 회고');
  await field(search, '자료 분류').selectOption('TEMPLATE');
  await button(search, '검색').click();
  await button(search, '양식 원문 열기').click();
  await search.getByText('새 회차 원문 회고', { exact: true }).waitFor();
  await leader.screenshot({ path: resolve(output, '46-team-search-desktop.png'), fullPage: true });
  await field(search, '검색어').fill('검토자료.txt');
  await field(search, '자료 분류').selectOption('MATERIAL');
  await button(search, '검색').click();
  await button(search, '검토자료.txt v1 내려받기').waitFor();
  await button(search, '검토자료.txt v2 내려받기').waitFor();

  await button(teamFiles, '검토자료.txt 첨부 철회').click();
  await button(leader.getByRole('dialog'), '첨부 철회').click();
  await status(teamFiles, '첨부를 철회했어요.').waitFor();
  const revoked = await member.request.get(address + '/api/files/' + oldFiles.items[0].id + '/content');
  assert.equal(revoked.status(), 404);
  await member.reload();
  await attachments.getByText('첨부한 파일이 없어요.', { exact: true }).waitFor();
  console.log('PASS #46 team template selection, upload error recovery, immutable file downloads, search and revocation');
}
