// From the repository root, pass the installed playwright-core/index.mjs. Nothing is served externally.
import assert from 'node:assert/strict';
import { writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const { build } = await import('../../../frontend/node_modules/vite/dist/node/index.js');
const root = resolve('frontend');
const entry = resolve(root, 'src/reuse-fixture.tsx').replaceAll('\\', '/');
const result = await build({
  root, configFile: false, logLevel: 'error',
  plugins: [{
    name: 'attachment-fixture',
    resolveId(id) { if (id === 'reuse-fixture') return entry; },
    load(id) {
      if (id !== entry) return;
      return [
        'import { createElement } from "react";',
        'import { createRoot } from "react-dom/client";',
        'import { AttachmentPanel } from "./features/meeting/AttachmentPanel";',
        'import "./styles.css"; import "./mobile.css"; import "./features/team/teams.css"; import "./features/meeting/meetings.css";',
        'const root = createRoot(document.querySelector("main")); const checkSession = () => {};',
        'window.mount = (canSelect=true, verified=true) => root.render(createElement(AttachmentPanel, {',
        '  accountId:"actor", checkSession, verified, context:{kind:"meeting", canUpload:true, canSelect,',
        '  teamId:"team", meetingId:"here"}})); window.mount();',
        'window.mountPrivate = () => root.render(createElement(AttachmentPanel, {key:"private",',
        '  accountId:"actor", checkSession, verified:true, context:{kind:"personal"}}));',
      ].join('\n');
    },
  }],
  build: { write: false, minify: false, rolldownOptions: { input: 'reuse-fixture', output: { codeSplitting: false } } },
});
const chunks = (Array.isArray(result) ? result[0] : result).output;
const code = chunks.find(c => c.isEntry).code;
const css = chunks.filter(c => c.fileName.endsWith('.css')).map(c => c.source).join('\n');
const browser = await chromium.launch({ channel: 'chrome' });
try {
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block' });
  const errors = [], writes = [], reads = [], unexpected = [];
  page.on('pageerror', e => errors.push(e.message));
  page.setDefaultTimeout(10000);
  const file = { name: '회의자료.txt', mimeType: 'text/plain', buffer: Buffer.alloc(65536, 65) };
  const asset = { id: 'source', rootFileId: 'source', version: 2, kind: 'ATTACHMENT', name: file.name,
    size: file.buffer.length, contentType: file.mimeType, meetingId: 'other', scope: 'MEETING',
    createdAt: '2026-12-25T00:00:00Z', latest: true, canManage: true };
  const here = { ...asset, id: 'attached', meetingId: 'here' };
  const personal = { ...asset, id:'private', meetingId:null, scope:'PRIVATE' };
  const privateWrites = [];
  let personalStatus = 502;
  const candidates = [here, ...[{ scope:'PRIVATE' }, { latest:false }, { canManage:false }, { kind:'CAPTURE' }, { size:1 },
    { name:'다른.txt' }, { contentType:'text/markdown' }].map((fields, i) => ({ ...asset, ...fields, id:'skip'+i })), asset];
  let reject = false, denyList = false, delay, extra = false;
  const catalog = '/api/teams/team/file-versions';
  const link = '/api/teams/team/meetings/here/files/source';
  await page.route('**/*', async route => {
    const req = route.request();
    const url = new URL(req.url()), path = url.pathname;
    if (url.host !== 'qa.invalid') return route.abort();
    if (req.isNavigationRequest()) return route.fulfill({ contentType:'text/html',
      body:'<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width"><body class="team-site"><main></main></body></html>' });
    if (path === '/api/csrf') return route.fulfill({ json:{ viewer:'actor', token:'fixture', headerName:'X-CSRF-TOKEN' } });
    if (req.method() === 'GET' && path === '/api/files' && url.search === '?meetingId=here')
      return route.fulfill({ json:{ items:[here], nextCursor:null } });
    if (req.method() === 'GET' && path === '/api/files' && !url.search)
      return route.fulfill({ json:{ items:[personal], nextCursor:null } });
    if (req.method() === 'GET' && path === catalog) {
      reads.push(url.search);
      if (delay) { const gate = delay; delay = null; await gate; }
      if (denyList) return route.fulfill({ status:403, json:{ code:'FORBIDDEN' } });
      const more = extra && !url.search;
      return route.fulfill({ json:{ items:more ? [here] : candidates, nextCursor:more ? 'next' : null } });
    }
    if (req.method() === 'PUT' || req.method() === 'POST') {
      const headers = req.headers();
      if (req.method()==='POST' && req.postDataBuffer()?.includes(Buffer.from('name="scope"\r\n\r\nPRIVATE'))) {
        privateWrites.push({ path:path+url.search, key:headers['idempotency-key'],
          bound:headers['x-expected-account']==='actor' && headers['x-csrf-token']==='fixture' });
        return route.fulfill({status:personalStatus,json:personalStatus===502?{code:'SERVER_ERROR'}:
          personalStatus===200?personal:{...personal,id:'new',version:path.endsWith('/versions')?3:1}});
      }
      if (url.search) unexpected.push('meeting upload query');
      writes.push({ path, method:req.method(), bytes:req.postDataBuffer()?.length ?? 0,
        bound:headers['x-expected-account'] === 'actor' && headers['x-csrf-token'] === 'fixture' });
      if (path === link) return reject ? route.fulfill({ status:404, json:{ code:'NOT_FOUND' } })
        : route.fulfill({ status:204 });
      if (path === '/api/files' || path === '/api/files/attached/versions')
        return route.fulfill({ status:201, json: path === '/api/files' ? here : { ...here, id:'revision', version:3 } });
    }
    unexpected.push(path);
    return route.abort();
  });
  await page.goto('https://qa.invalid/');
  await page.addStyleTag({ content:css });
  await page.addScriptTag({ content:code, type:'module' });
  const button = name => page.getByRole('button', { name, exact:true });
  const pick = f => page.getByLabel('첨부할 파일', { exact:true }).setInputFiles(f);
  const start = async () => { await button('파일 첨부').click(); await pick(file); };
  const reuse = button('이 버전 연결');
  const reusePrivate = page.getByRole('checkbox',{name:'동일한 개인 파일이면 기존 버전 사용'});
  await start();
  await reuse.waitFor();
  assert.equal(await reusePrivate.count(),0);
  assert.equal(await reuse.count(), 1);
  await page.getByText(/내용은 다를 수 있어요/).waitFor();
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  if (process.argv[3]) await page.locator('.catalog-panel').screenshot({ path:resolve(process.argv[3], 'reuse-files.png') });
  assert.equal(writes.length, 0);
  await reuse.click();
  await page.getByText(/기존 팀 파일 버전을/).waitFor();
  assert.deepEqual(writes, [{ path:link, method:'PUT', bytes:0, bound:true }]);
  await start();
  await reuse.waitFor();
  await button('업로드').click();
  await page.getByText('파일을 첨부했어요.', { exact:true }).waitFor();
  assert.equal(writes[1].path, '/api/files');
  assert.ok(writes[1].bytes > file.buffer.length);
  const limit = reads.length;
  await button(file.name + ' 새 버전 올리기').click();
  await pick(file);
  assert.equal(await reusePrivate.count(),0);
  await button('업로드').click();
  await page.getByText(/원본과 내용이 같아요/).waitFor();
  assert.equal(writes.length, 2);
  await pick({ ...file, buffer:Buffer.alloc(file.buffer.length, 66) });
  await button('업로드').click();
  await page.getByText(/팀 파일에 저장했어요/).waitFor();
  assert.equal(writes[2].path, '/api/files/attached/versions');
  assert.equal(reads.length, limit);
  // Old response resolves after another file was selected.
  let release;
  delay = new Promise(done => { release = done; });
  const next = page.waitForRequest(r => r.url().endsWith(catalog));
  await start();
  await next;
  await pick({ ...file, name:'변경.txt' });
  release();
  await page.getByText('팀 파일 확인 중').waitFor({ state:'hidden' });
  assert.equal(await reuse.count(), 0);
  await pick(file);
  await reuse.waitFor();
  await page.evaluate(() => window.mount(false));
  await reuse.waitFor({ state:'hidden' });
  const memberRequests = reads.length;
  await pick({ ...file, name:'멤버.txt' });
  await button('닫기').click();
  assert.equal(reads.length, memberRequests);
  await page.evaluate(() => window.mount());
  denyList = true;
  await start();
  await page.getByText(/팀 파일을 확인하지 못했어요/).waitFor();
  assert.equal(await reuse.count(), 0);
  await button('닫기').click();
  denyList = false;
  extra = true;
  reject = true;
  await start();
  await button('다음 팀 파일에서도 찾기').click();
  await reuse.click();
  await page.getByRole('alert').waitFor();
  assert.equal(await reuse.count(), 0);
  assert.equal(writes.length, 4);
  assert.equal(writes[3].method, 'PUT');
  assert.ok(writes.every(w => w.bound));
  assert.ok(reads.every(q => q === '' || q === '?cursor=next'));
  // A lost response for one intent cannot be replayed as the other. Restore
  // each key only for the same mode, file and account, even across form remounts.
  await page.evaluate(()=>window.mountPrivate());
  await page.getByRole('heading',{name:'내 파일'}).waitFor();
  await start();
  assert.equal(await reusePrivate.isChecked(),false);
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth <= innerWidth),true);
  if (process.argv[3]) await page.locator('.catalog-panel').screenshot({ path:resolve(process.argv[3], 'reuse-private.png') });
  await button('업로드').click();
  await button('다시 올리기').waitFor();
  await reusePrivate.check();
  await button('업로드').click();
  await button('다시 올리기').waitFor();
  const pending = await page.evaluate(()=>Object.entries(sessionStorage).filter(([k])=>k.startsWith('oneul.pending.')));
  assert.equal(pending.length,2);
  assert.ok(!JSON.stringify(pending).includes(file.name));
  assert.notEqual(privateWrites[0].key,privateWrites[1].key);
  personalStatus=201;
  await reusePrivate.uncheck();
  await button('업로드').click();
  await page.getByText('파일을 첨부했어요.',{exact:true}).waitFor();
  assert.equal(privateWrites[2].key,privateWrites[0].key);
  await start();
  assert.equal(await reusePrivate.isChecked(),false);
  await reusePrivate.check();
  personalStatus=200;
  await button('업로드').click();
  await page.getByText(/내 파일에서 .* v2 버전을 확인했어요/).waitFor();
  assert.equal(privateWrites[3].key,privateWrites[1].key);
  assert.equal(await page.evaluate(()=>Object.keys(sessionStorage).filter(k=>k.startsWith('oneul.pending.')).length),0);
  personalStatus=201;
  await start();
  await reusePrivate.check();
  await button('업로드').click();
  await page.getByText('파일을 첨부했어요.',{exact:true}).waitFor();
  assert.notEqual(privateWrites[4].key,privateWrites[3].key);
  await button(file.name + ' 새 버전 올리기').click();
  await pick({ ...file, buffer:Buffer.from('수정본') });
  assert.equal(await reusePrivate.count(),0);
  await button('업로드').click();
  await page.getByText(/v3을 저장했어요/).waitFor();
  const optIn='/api/files?reusePrivate=true';
  assert.deepEqual(privateWrites.map(w=>w.path),['/api/files',optIn,'/api/files',optIn,optIn,'/api/files/private/versions']);
  assert.ok(privateWrites.every(w=>w.key && w.bound));
  assert.deepEqual(unexpected, []);
  assert.deepEqual(errors, []);
  const receipt = { browser:browser.version(), synthetic:true, mobileWidth:390, localFileBytes:file.buffer.length,
    listed:candidates.length, offered:1, reads:reads.length, contentReads:0, writes, errors,
    privateUpload:{attempts:privateWrites.length,defaultOff:true,recoveredKeys:2,reused:true,created:true,version:true}};
  if (process.argv[3]) await writeFile(resolve(process.argv[3], 'reuse-files.json'), JSON.stringify(receipt, null, 2) + '\n');
  console.log(JSON.stringify(receipt));
} finally {
  await browser.close();
}
