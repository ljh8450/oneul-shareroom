// node scripts/team-task-files-smoke.mjs <playwright-core/index.mjs> <output> [--webkit]
// Actual React build, intercepted requests and synthetic team data only.
import assert from 'node:assert/strict';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]), dist = resolve('frontend/dist');
mkdirSync(out, { recursive: true });
const apple = process.argv.includes('--webkit');
const origin = 'https://qa.invalid', today = '2026-12-26';
const id = n => '11111111-1111-4111-8111-' + String(n).padStart(12, '0');
const team = { id: id(1), name: '토요 독서 모임', role: 'MEMBER' };
const members = ['지우', '민서', '준호'].map((displayName, i) => ({
  displayName, membershipId: id(2+i), accountId: id(5+i), role: i ? 'MEMBER' : 'LEADER',
}));
const me = members[1];
const room = { id: id(8), teamId: team.id, title: '12월 독서 토론', version: 1 };
const goals = ['독서 목록 정리', '다음 모임 장소 예약'].map((title, i) => ({
  title, id: id(10+i), owner: members[i+1].membershipId, state: i ? 'TODO' : 'DONE', notes: '', due: null, version: 1,
}));
const preparations = ['토론 질문 준비', '저자 소개', '인상 깊은 구절 찾기'].map((title, i) => ({
  title, id: id(20+i), assigneeMembershipId: members[i+1]?.membershipId ?? null,
  dueKind: 'MEETING_START', dueAt: null, fixedDueAt: null, version: 1,
}));
const teamPath = '/teams/' + team.id, roomPath = teamPath + '/meetings/' + room.id;
const teamScope = { scope: 'TEAM', teamId: team.id };
const goalScope = { ...teamScope, goalId: goals[0].id };
const prepScope = { scope: 'MEETING', meetingId: room.id, preparationId: preparations[0].id };
// Device clock is deliberately several days behind the server. Keep the full instant on restore.
const revokedAt = '2026-12-31T12:00:00.123456Z', expiresAt = '2027-01-30T12:00:00.123456Z';
const serverTime = '2027-01-01T13:00:00Z';
const captured = { id: id(35), title: preparations[0].title, memo: '개인 메모', version: 1, plannedDate: null,
  capturedDate: today, dueAt: null, completedAt: null,
  source: { teamId: team.id, meetingId: room.id, preparationId: preparations[0].id, meetingStatus: 'COMPLETED' } };
const catalog = items => ({ items, nextCursor: null });
const notices = { sendScheduleChanges: true, includeRolePreparationInReminder: true, notifyAssigneesAfterCloseout: true };
const button = (el, name) => el.getByRole('button', { name, exact: true });
const browser = apple ? await webkit.launch() : await chromium.launch({ channel: 'chrome' });
const results = [];
try {
  for (const width of apple ? [390] : [390, 320, 1280]) {
    const mobile = width <= 640;
    const page = await browser.newPage({ viewport: { width, height: 844 }, serviceWorkers: 'block',
      isMobile: mobile, hasTouch: mobile, locale: 'ko-KR', timezoneId: 'Asia/Seoul' });
    page.setDefaultTimeout(8000);
    await page.clock.setFixedTime(new Date(today + 'T09:00:00+09:00'));
    await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: origin }]);
    const files = [], reads = [], writes = [], errors = [], saved = new Map();
    const trash = [], trashReads = [], restores = [];
    let downloads = 0, restoreTransfers = 0;
    let teamCatalogs = 0, teamTemplates = 0, roomTemplates = 0;
    let meeting = null, form, loseResponse = true, reassign = false;
    page.on('pageerror', e => errors.push(e.message));
    await page.routeWebSocket('**/*', socket => socket.close());
    // Playwright's request metadata may omit the file part on WebKit.
    await page.exposeFunction('observeUpload', entry => { form = entry; });
    await page.addInitScript(() => {
      const original = window.fetch;
      window.fetch = async (path, options) => {
        if (options?.body instanceof FormData) {
          const { file, ...fields } = Object.fromEntries(options.body);
          await window.observeUpload({ fields, name: file.name, size: file.size });
        }
        return original.call(window, path, options);
      };
    });
    await page.route('**/*', route => {
      const req = route.request(), url = new URL(req.url()), path = url.pathname;
      const json = (data, status = 200) => route.fulfill({ json: data, status });
      if (url.origin !== origin) return route.abort();
      if (req.isNavigationRequest() || /^\/(assets|icons)\//.test(path)) {
        const file = resolve(dist, req.isNavigationRequest() ? 'index.html' : path.slice(1));
        assert.ok(file.startsWith(dist + sep));
        return route.fulfill({ path: file });
      }
      if (path === '/api/files/trash' && req.method() === 'GET') {
        if (req.headers()['x-expected-account'] !== me.accountId) errors.push('unbound trash read');
        const { limit, ...query } = Object.fromEntries(url.searchParams);
        trashReads.push(query);
        const rows = trash.filter(file => (query.teamId === team.id || query.meetingId && file.meetingId === query.meetingId)
          && (!query.goalId || file.goalId === query.goalId)
          && (!query.preparationId || file.preparationId === query.preparationId));
        return json({ ...catalog(rows.map(row => ({ id: row.rootFileId, name: row.name, versionCount: row.version,
          revokedAt, expiresAt }))), serverTime });
      }
      if (path === '/api/files' && req.method() === 'GET') {
        const query = Object.fromEntries(url.searchParams);
        reads.push(query);
        if (!query.goalId && !query.preparationId) return json(catalog(files.filter(row =>
          query.meetingId ? row.meetingId === query.meetingId : row.scope === 'PRIVATE')));
        const goal = goals.find(g => g.id === query.goalId && query.teamId === team.id);
        const prep = preparations.find(p => p.id === query.preparationId && query.meetingId === room.id);
        if (!goal && !prep) return json({}, 404);
        if (req.headers()['x-expected-account'] !== me.accountId) errors.push('unbound task read');
        const canUpload = goal ? goal.owner === me.membershipId : meeting.status !== 'CANCELED' &&
          ((!reassign && prep.assigneeMembershipId === me.membershipId) ||
            (!prep.assigneeMembershipId && meeting.status !== 'COMPLETED'));
        const rows = files.filter(row => goal ? row.goalId === goal.id : row.preparationId === prep.id);
        const start = query.cursor ? rows.findIndex(row => row.id === query.cursor) + 1 : 0;
        const items = rows.slice(start, start + 2).map(row => ({ ...row, canRevise: canUpload }));
        return json({ items, nextCursor: rows.length > start + 2 ? items.at(-1).id : null, canUpload });
      }
      if (path === '/api' + teamPath + '/file-versions') {
        teamCatalogs++;
        return json(catalog(files));
      }
      if (path === '/api' + teamPath + '/templates') teamTemplates++;
      if (path === '/api' + roomPath + '/template-versions') roomTemplates++;
      if (path.startsWith('/api/files/') && path.endsWith('/content')) {
        downloads++;
        return route.fulfill({ contentType: 'text/plain', body: 'fixture' });
      }
      if (path.startsWith('/api/files') && req.method() !== 'GET') {
        const headers = req.headers(), key = headers['idempotency-key'];
        if (headers['x-expected-account'] !== me.accountId || headers['x-csrf-token'] !== 'test') errors.push('unbound write');
        if (req.method() === 'DELETE') {
          const index = files.findIndex(file => path === '/api/files/' + file.id);
          if (index < 0) return json({}, 404);
          trash.push(...files.splice(index, 1));
          return route.fulfill({ status: 204 });
        }
        if (path.endsWith('/restore') && req.method() === 'POST') {
          const index = trash.findIndex(file => path === '/api/files/' + file.rootFileId + '/restore');
          if (index < 0) return json({}, 404);
          if (url.searchParams.get('revokedAt') !== revokedAt) return json({ code: 'VERSION_CONFLICT' }, 409);
          if (req.postDataBuffer()?.length || form) errors.push('restore sent a body');
          restores.push(trash[index].rootFileId);
          files.unshift(...trash.splice(index, 1));
          return route.fulfill({ status: 204 });
        }
        if (!form || !key || req.method() !== 'POST' || url.search) return json({}, 400);
        const { name, size, fields } = form;
        form = null;
        writes.push({ name, size, fields, key, path });
        if (reassign && fields.preparationId) return json({ code: 'FORBIDDEN' }, 403);
        if (saved.has(key)) return json(saved.get(key));
        const source = files.find(row => path === '/api/files/' + row.id + '/versions');
        if (!source && path !== '/api/files') return json({}, 404);
        const fileId = id(100 + writes.length);
        const record = { id: fileId, rootFileId: source?.rootFileId ?? fileId, version: (source?.version ?? 0) + 1,
          name, size, contentType: 'text/plain', scope: fields.scope, meetingId: fields.meetingId ?? null,
          preparationId: fields.preparationId ?? null, goalId: fields.goalId ?? null,
          taskTitle: [...goals, ...preparations].find(t => t.id === (fields.goalId ?? fields.preparationId))?.title ?? null,
          kind: fields.kind, sourceFileId: source?.id ?? null, latest: true, canManage: true, canRevise: true,
          createdAt: today + 'T00:00:00Z' };
        if (source) files.splice(files.indexOf(source), 1);
        files.unshift(record);
        saved.set(key, record);
        if (loseResponse) { loseResponse = false; return json({ code: 'SERVER_ERROR' }, 503); }
        return json(record, 201);
      }
      const data = {
        '/api/me': { id: me.accountId, displayName: me.displayName, today, timeZone: 'Asia/Seoul' },
        '/api/teams': catalog([team]),
        '/api/today': { date: today, timeZone: 'Asia/Seoul', meetings: [], events: [], tasks: [captured],
          unplannedTasks: [], progress: { total: 1, done: 0 } },
        '/api/today/live-stages': catalog([]),
        ['/api/planner/days/' + today + '/routine']: { date: today, entries: [], templates: [] },
        ['/api/planner/reflections/' + today + '/candidates']: { reflection: null, candidates: [] },
        ['/api/planner/weeks/' + today]: { days: [] },
        '/api/ai/jobs': [], '/api/ai/planner-targets': [],
        '/api/csrf': { viewer: me.accountId, headerName: 'X-CSRF-TOKEN', token: 'test' },
        '/api/inbox/unread-count': { viewer: me.accountId, notices: 0, interactions: 0 },
        ['/api' + teamPath]: { team, members, activeInvitationId: null },
        ['/api' + teamPath + '/board']: { today, goals, links: [], cheers: [] },
        ['/api' + teamPath + '/meetings']: { current: meeting, recent: [] },
        ['/api' + teamPath + '/entitlement']: { searchEnabled: true, auditHistoryEnabled: false },
        ['/api' + teamPath + '/notice-preferences/me']: { policy: { ...notices, scope: 'ALL' }, preferences: notices },
        ['/api' + roomPath]: { meeting, preparations, materials: [], reminderEnabled: false },
        ['/api' + roomPath + '/attendance']: { version: 1, entries: [], confirmedAt: null },
        ['/api' + roomPath + '/stage']: { status: 'NOT_STARTED', slide: null },
        ['/api' + roomPath + '/feedback-transfers']: { items: [], nextMeetingId: null },
        ['/api' + roomPath + '/recording-consent/me']: { ready: false, allowed: false, epoch: 'test', policyVersion: '1' },
      };
      if (data[path]) return json(data[path]);
      if (/\/(materials|availability|shared-tasks|templates|template-versions|drafts|decks|feedback|followup-agenda)$/.test(path))
        return json(catalog([]));
      return json({}, 404);
    });
    const choose = view => page.locator('.mobile-views button[data-view="' + view + '"]').first().click();
    const fits = async el => {
      assert.ok(await el.evaluate(node => document.documentElement.scrollWidth <= innerWidth &&
        node.scrollWidth <= node.clientWidth + 1), 'overflow ' + width);
    };
    const shot = async (name, el) => {
      await el.evaluate(async node => {
        await document.fonts.ready;
        node.scrollIntoView({ block: node.clientHeight > innerHeight * .65 ? 'start' : 'center', behavior: 'instant' });
      });
      await fits(el);
      await page.screenshot({ path: resolve(out, name + '-' + width + '.png'), animations: 'disabled' });
    };
    const download = (el, name) => button(el, name + ' 내려받기');
    const revokeAndRestore = async (panel, file, target, testCancel = false) => {
      const before = restores.length, uploadCount = writes.length, downloadCount = downloads;
      const revoke = page.getByRole('dialog', { name: '이 첨부를 철회할까요?' });
      await button(panel, file.name + ' 첨부 철회').click();
      if (testCancel) {
        await revoke.getByText(file.name, { exact: true }).waitFor();
        const warning = await revoke.innerText();
        assert.match(warning, /모든 버전이 즉시 숨겨지고/);
        assert.match(warning, /권한이 있는 소유자나 팀장/);
        assert.match(warning, /취소된 회차나 삭제된 업무/);
        assert.match(warning, /휴지통.*복구/);
        assert.match(warning, /30일.*영구 삭제/);
        assert.match(warning, /다른 회차나 문서.*모든 버전을 숨긴 채 보관/);
        await shot('team-revoke', revoke);
        await button(revoke, '돌아가기').click();
        assert.ok(files.includes(file));
        await button(panel, file.name + ' 첨부 철회').click();
      }
      await button(revoke, '첨부 철회').click();
      await download(panel, file.name).waitFor({ state: 'hidden' });
      assert.ok(!files.includes(file));
      assert.deepEqual(trash, [file]);
      assert.equal(trashReads.length, before, 'no trash reads until explicitly opened');
      await button(panel, '휴지통').click();
      const bin = panel.getByRole('region', { name: '파일 휴지통' });
      const recover = button(bin, file.name + ' 복구');
      await recover.waitFor();
      assert.deepEqual(trashReads.at(-1), target);
      const meta = await bin.innerText();
      assert.ok(meta.includes('버전 ' + file.version + '개'));
      assert.match(meta, /29일 남음/);
      assert.match(meta, /복구 기한/);
      assert.equal(await bin.getByRole('button', { name: /내려받기|새 버전 올리기/ }).count(), 0);
      await fits(bin);
      const dialog = page.getByRole('dialog', { name: '이 파일을 복구할까요?' });
      if (testCancel) {
        await shot('team-trash', bin);
        await recover.click();
        assert.ok((await dialog.innerText()).includes(file.name));
        assert.match(await dialog.innerText(), /팀원/);
        await shot('team-restore', dialog);
        await button(dialog, '돌아가기').click();
        await recover.waitFor();
        assert.equal(restores.length, before);
      }
      await recover.click();
      await button(dialog, '복구하기').click();
      await bin.waitFor({ state: 'hidden' });
      await download(panel, file.name).waitFor();
      assert.equal(restores.length, before + 1);
      assert.equal(restores.at(-1), file.rootFileId);
      assert.deepEqual(trash, []);
      restoreTransfers += downloads - downloadCount + writes.length - uploadCount;
      assert.equal(restoreTransfers, 0, 'restoration needs no file upload or download');
    };
    const upload = async (el, name, scope, { source, retry = false } = {}) => {
      const before = writes.length, count = files.length;
      await button(el, source ? source.name + ' 새 버전 올리기' : '파일 첨부').click();
      await el.getByLabel('첨부할 파일', { exact: true }).setInputFiles({
        name, mimeType: 'text/plain', buffer: Buffer.from('fixture'),
      });
      assert.equal(await el.getByText(/동일한 개인 파일/).count(), 0);
      await fits(el);
      await button(el, '업로드').click();
      if (retry) await button(el, '다시 올리기').click();
      await download(el, name).waitFor();
      if (retry) assert.deepEqual(writes[before], writes[before+1]);
      assert.equal(writes.length, before + (retry ? 2 : 1));
      assert.equal(files.length, count + (source ? 0 : 1));
      assert.deepEqual(writes.at(-1).fields, { ...scope, kind: 'ATTACHMENT' });
      assert.equal(writes.at(-1).size, 7);
      assert.equal(writes.at(-1).path, source ? '/api/files/' + source.id + '/versions' : '/api/files');
      return files[0];
    };
    const library = page.getByRole('region', { name: '팀 파일', exact: true });
    const openLibrary = async () => { await choose('자료'); await choose('팀 파일'); await library.waitFor(); };
    const openTask = async (row, item) => {
      const [loaded] = await Promise.all([
        page.waitForResponse(response => {
          const url = new URL(response.url());
          return url.pathname === '/api/files' && (url.searchParams.get('goalId') ?? url.searchParams.get('preparationId')) === item.id;
        }),
        button(row, item.title + ' 업무 파일').click(),
      ]);
      assert.equal(loaded.status(), 200);
      if ((await loaded.json()).canUpload) await button(row, '파일 첨부').waitFor();
      else await row.getByText('이 업무에는 새 파일을 올릴 수 없어요.', { exact: true }).waitFor();
    };
    const goal = page.locator('.board-goal').first();
    const prep = i => page.locator('#preparation-' + preparations[i].id).locator('..');
    const openRoom = async status => {
      meeting = { ...room, status, startsAt: status === 'UNSCHEDULED' ? null : today + 'T01:00:00Z' };
      await page.goto(origin + roomPath);
      await choose('준비');
      await prep(0).waitFor();
    };

    await page.goto(origin + teamPath);
    await page.getByText('열린 회차가 없어요.', { exact: true }).waitFor();
    const teamEntry = { teamCatalogs, teamTemplates };
    if (mobile) assert.deepEqual(teamEntry, { teamCatalogs: 0, teamTemplates: 0 });
    await choose('자료');
    await button(page, '팀 파일로 이동').click();
    await page.locator('.mobile-views[data-current="팀 파일"]').waitFor();
    await library.getByText('팀에 올린 파일이 없어요.', { exact: true }).waitFor();
    assert.equal(teamCatalogs, 1);
    if (mobile) assert.equal(teamTemplates, 0);
    await choose('양식');
    await page.getByText('등록된 팀 양식이 없어요.', { exact: true }).waitFor();
    await choose('팀 파일');
    assert.equal(teamTemplates, 1);
    assert.equal(teamCatalogs, 1);
    const first = await upload(library, '모임 안내.txt', teamScope, { retry: true });
    await library.getByText('팀 공용', { exact: true }).waitFor();
    await shot('team-files', library);
    const second = await upload(library, '모임 안내 수정본.txt', teamScope, { source: first });
    await Promise.all([page.waitForResponse(origin + '/api/files/' + second.id + '/content'), download(library, second.name).click()]);
    await choose('업무·응원');
    assert.deepEqual(reads, [], 'no up-front per-task requests');
    await openTask(goal, goals[0]);
    const boardFile = await upload(goal, '도서 목록.txt', goalScope);
    assert.deepEqual(reads.at(-1), { teamId: team.id, goalId: goals[0].id });
    await shot('board-files', goal);
    await revokeAndRestore(goal, boardFile, { teamId: team.id, goalId: goals[0].id });
    const otherGoal = page.locator('.board-goal').nth(1);
    await openTask(otherGoal, goals[1]);
    assert.equal(await button(otherGoal, '파일 첨부').count(), 0);
    await openLibrary();
    await download(library, boardFile.name).waitFor();
    await library.getByText('팀 업무 · ' + goals[0].title, { exact: true }).waitFor();
    await upload(library, '도서 목록 수정.txt', goalScope, { source: boardFile });
    await revokeAndRestore(library, second, { teamId: team.id }, true);
    await download(library, '도서 목록 수정.txt').waitFor();

    for (const status of ['UNSCHEDULED', 'SCHEDULED', 'COMPLETED']) {
      await openRoom(status);
      await openTask(prep(0), preparations[0]);
      const name = { UNSCHEDULED: '토론 초안.txt', SCHEDULED: '발표 메모.txt', COMPLETED: '토론 결과.txt' }[status];
      const file = await upload(prep(0), name, prepScope);
      assert.ok(reads.some(r => r.meetingId === room.id && r.preparationId === preparations[0].id));
      assert.equal(await download(prep(0), '도서 목록 수정.txt').count(), 0);
      await shot(status.toLowerCase(), prep(0));
      if (status === 'UNSCHEDULED') {
        await revokeAndRestore(prep(0), file, { meetingId: room.id, preparationId: preparations[0].id });
        await page.goto(origin + teamPath);
        await openTask(prep(0), preparations[0]);
        await download(prep(0), name).waitFor();
        await shot('current', prep(0));
      }
      if (status === 'SCHEDULED') {
        await openTask(prep(2), preparations[2]);
        await button(prep(2), '파일 첨부').waitFor();
        // Assignment changed elsewhere while the selected file was still local.
        await button(prep(0), '파일 첨부').click();
        await prep(0).getByLabel('첨부할 파일', { exact: true }).setInputFiles({
          name: '담당 변경.txt', mimeType: 'text/plain', buffer: Buffer.from('fixture'),
        });
        reassign = true;
        const [rejected, updated] = await Promise.all([
          page.waitForResponse(r => r.request().method() === 'POST' && r.url() === origin + '/api/files'),
          page.waitForResponse(r => new URL(r.url()).searchParams.get('preparationId') === preparations[0].id),
          button(prep(0), '업로드').click(),
        ]);
        assert.equal(rejected.status(), 403);
        assert.equal((await updated.json()).canUpload, false);
        await prep(0).getByText('이 업무에는 새 파일을 올릴 수 없어요.', { exact: true }).waitFor();
        assert.ok(await button(prep(0), '업로드').isDisabled());
        await button(prep(0), '닫기').click();
        await download(prep(0), name).waitFor();
        assert.equal(await button(prep(0), '파일 첨부').count(), 0);
        assert.equal(await download(prep(0), '담당 변경.txt').count(), 0);
        reassign = false;
      }
      if (status === 'COMPLETED') {
        await button(prep(0), '더 보기').click();
        await download(prep(0), '토론 초안.txt').waitFor();
        await button(prep(0), '파일 첨부').waitFor();
        await openTask(prep(1), preparations[1]);
        await openTask(prep(2), preparations[2]);
        for (const i of [1, 2]) {
          assert.equal(await button(prep(i), '파일 첨부').count(), 0);
          assert.equal(await download(prep(i), name).count(), 0);
        }
        await choose('자료');
        await choose('첨부');
        const attachments = page.getByRole('region', { name: '회차 첨부', exact: true });
        await download(attachments, file.name).waitFor();
        assert.equal(await button(attachments, '파일 첨부').count(), 0);
        await revokeAndRestore(attachments, file, { meetingId: room.id });
      }
    }
    await page.goto(origin + '/today');
    if (mobile) {
      await page.locator('.today-tools summary').click();
      await choose('내 준비');
    }
    const myTask = page.locator('#task-' + captured.id);
    await button(myTask, captured.title).click();
    await openTask(myTask, preparations[0]);
    await download(myTask, '토론 결과.txt').waitFor();
    await upload(myTask, '토론 추가 질문.txt', prepScope);
    assert.equal(await myTask.getByLabel('개인 메모').inputValue(), captured.memo);
    await shot('today', myTask);
    if (mobile) await choose('내 파일');
    const personal = page.getByRole('region', { name: '내 파일', exact: true });
    await personal.waitFor();
    assert.equal(await personal.getByRole('button', { name: /내려받기/ }).count(), 0);
    await openRoom('CANCELED');
    await openTask(prep(0), preparations[0]);
    await download(prep(0), '토론 추가 질문.txt').waitFor();
    assert.equal(await button(prep(0), '파일 첨부').count(), 0);
    assert.equal(await prep(0).getByRole('button', { name: /새 버전 올리기/ }).count(), 0);
    assert.deepEqual(errors, []);
    if (mobile) assert.equal(roomTemplates, 0);
    assert.equal(trashReads.length, 4);
    assert.equal(restores.length, 4);
    const summary = { width, teamEntry, roomTemplates, writes: writes.length, saved: saved.size,
      taskQueries: reads.filter(r => r.preparationId || r.goalId).length,
      trashReads: trashReads.length, restores: restores.length, restoreTransfers };
    results.push(summary);
    console.log('PASS', summary);
    await page.close();
  }
  writeFileSync(resolve(out, 'team-task-files.json'), JSON.stringify({ synthetic: true, browser: browser.version(), results }, null, 2) + '\n');
} finally { await browser.close(); }
