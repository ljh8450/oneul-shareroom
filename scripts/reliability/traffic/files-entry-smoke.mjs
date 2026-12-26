// All HTTP is intercepted. Run from the repository root with Chrome installed.
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(process.env.SHAREROOM_PLAYWRIGHT_MODULE
  ? pathToFileURL(resolve(process.env.SHAREROOM_PLAYWRIGHT_MODULE)).href : 'playwright-core');
const baseline = process.argv.includes('--previous');
const dist = resolve(process.argv[2] ?? 'frontend/dist');
const origin = 'https://qa.invalid';
const me = '11111111-1111-4111-8111-111111111111';
const roomId = '22222222-2222-4222-8222-222222222222';
const other = '33333333-3333-4333-8333-333333333333';
const team = '/api/teams/' + me, room = team + '/meetings/' + roomId;
const date = '2026-12-25';
const day = {date, timeZone:'Asia/Seoul', meetings:[], events:[], tasks:[], unplannedTasks:[],progress:{total:0,done:0}};
const empty = {items: [], nextCursor: null};
const fixture = {
  '/api/today': day, '/api/today/live-stages': empty,
  '/api/planner/routine-templates': empty,
  ['/api/planner/days/' + date + '/routine']: {date, templateId:null, entries:[]},
  ['/api/planner/reflections/' + date + '/candidates']: {reflection:null,candidates:[]},
  ['/api/planner/weeks/' + date]: {days: []},
  '/api/ai/jobs': [], '/api/ai/planner-targets': [],
  [team]: {team: {id:me,name:'시험', role:'LEADER'},members:[{membershipId:me,accountId:me,role:'LEADER',displayName:'시험'}]},
  [team+'/materials']: empty,
  [room]: {meeting:{ id:roomId, teamId:me, title:'회의', status:'SCHEDULED',startsAt:date+'T10:00:00Z',version:1 },
    materials:[],preparations:[],reminderEnabled:false},
  [room+'/shared-tasks']: empty, [room+'/stage']: {status:'NOT_STARTED',slide:null}, [room+'/stage/decks']:empty,
  [room+'/followup-agenda']:empty, [room+'/feedback']:empty, [room+'/feedback-transfers']:{items:[],nextMeetingId:null},
  [room+'/chat/notice-source']:{message:null}, [room+'/recording-consent/me']:{ready:false,allowed:false,epoch:'test',policyVersion:'1'},
};

function file(id, meeting) {
  return {id,rootFileId:id,scope:meeting?'MEETING':'PRIVATE',meetingId:meeting?roomId:null,
    version:1,name:id+'.txt',size:8,contentType:'text/plain',kind:'ATTACHMENT',sourceFileId:null,
    createdAt:date+'T10:00:00Z',canManage:true,latest:true};
}

const browser = await chromium.launch({channel:'chrome'});
async function run(mode) {
  const meeting = mode === 'meeting';
  const page = await browser.newPage({viewport:{width:1280,height:850},serviceWorkers:'block'});
  page.setDefaultTimeout(5000);
  if (mode === 'trash-expiry') await page.clock.install({time:new Date(date+'T10:00:00Z')});
  await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
  await page.addInitScript(() => {
    window.EventSource = class extends EventTarget {
      constructor(){super();queueMicrotask(()=>{this.onopen?.();this.dispatchEvent(new Event('ready'));});}
      close(){}
    };
  });
  const errors = [], reads = [], writes = [];
  const trashReads = [], restoreAttempts = [];
  const expired = { id:'prior', name:'prior.txt', versionCount:1,
    revokedAt:'2026-12-02T10:00:00Z', expiresAt:'2027-01-01T10:00:00Z' };
  let withdrawn = { id:'first', name:'first.txt', versionCount:1,
    revokedAt:'2026-12-25T10:00:00.123456Z', expiresAt:'2027-01-24T10:00:00.123456Z' };
  let expiredVisible = true;
  const pending = Promise.withResolvers();
  const initial = Promise.withResolvers();
  let actor = me, list = [file('first',meeting)], denied = false;
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/*', async route => {
    const req=route.request(), url=new URL(req.url()), path=url.pathname;
    if (url.origin !== origin) return route.abort();
    if (req.isNavigationRequest()) return route.fulfill({path:resolve(dist,'index.html')});
    if (/^\/assets\/[\w.-]+\.(js|css)$/.test(path)) return route.fulfill({path:resolve(dist,path.slice(1))});
    const reply = json => route.fulfill({json});
    if (path === '/api/me') {
      const account = {id:actor,displayName:'시험',today:date,timeZone:'Asia/Seoul'};
      return reply(req.headers()['x-include-today']==='1'?{account,viewer:actor,day}:account);
    }
    if (path === '/api/inbox/unread-count') return reply({viewer:actor,notices:0,interactions:0});
    if (path === '/api/csrf') return reply({viewer:actor,token:'test',headerName:'X-CSRF-TOKEN'});
    if (path === '/api/files/trash') {
      if (req.method() !== 'GET' || req.headers()['x-expected-account'] !== actor) errors.push('unbound trash read');
      if ([...url.searchParams.keys()].some(key => !['cursor','limit'].includes(key))) errors.push('wrong trash scope');
      const cursor = url.searchParams.get('cursor');
      trashReads.push(cursor ?? 'start');
      if (mode === 'trash-switch') await pending.promise;
      if (mode === 'trash' && trashReads.length === 1) return route.fulfill({status:503,json:{code:'SERVER_ERROR'}});
      const items = cursor ? [expired] : withdrawn ? [withdrawn] : [];
      return reply({ items, nextCursor:!cursor && expiredVisible ? withdrawn?.id : null, serverTime:'2027-01-01T09:59:30Z' });
    }
    if (path.startsWith('/api/files/') && path.endsWith('/content')) errors.push('unexpected content request');
    if (path === '/api/files' && req.method()==='GET') {
      const cursor = url.searchParams.get('cursor');
      if (url.searchParams.get('meetingId') !== (meeting?roomId:null)) errors.push('wrong room');
      if (!baseline && req.headers()['x-expected-account']!==actor) errors.push('wrong viewer');
      reads.push(cursor?'more':'first');
      const current = {items:cursor?[file('older',meeting)]:list,nextCursor:!cursor && mode==='today'?'next':null};
      initial.resolve();
      if ((mode==='switch' || mode==='cancel-ai') && reads.length===1) await pending.promise;
      if (denied) return route.fulfill({status:403,json:{code:'FORBIDDEN'}});
      if (mode==='failure' && reads.length===1) return route.fulfill({status:503,json:{code:'SERVER_ERROR'}});
      return reply(current);
    }
    if (path.startsWith('/api/files') && ['DELETE','POST'].includes(req.method())) {
      if (req.headers()['x-csrf-token']!=='test' || req.headers()['x-expected-account']!==actor) errors.push('unbound write');
      writes.push(req.method());
      if (req.method()==='DELETE') {list=[];return route.fulfill({status:204});}
      if (path.endsWith('/restore')) {
        const row = path === '/api/files/prior/restore' ? expired : withdrawn;
        if (req.method() !== 'POST' || req.postDataBuffer()?.length || path !== '/api/files/' + row?.id + '/restore'
            || url.searchParams.get('revokedAt') !== row?.revokedAt) errors.push('incorrect restore request');
        if (row === expired) {
          expiredVisible = false;
          restoreAttempts.push(404);
          return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
        }
        // Another client restored and withdrew this family again. Never replay the old request.
        if (mode === 'trash' && restoreAttempts.length === 1) {
          withdrawn = {...withdrawn, revokedAt:'2026-12-26T10:00:00.123456Z', expiresAt:'2027-01-25T10:00:00.123456Z'};
          restoreAttempts.push(409);
          return route.fulfill({status:409,json:{code:'VERSION_CONFLICT'}});
        }
        withdrawn = null;
        list = [file('first',false)];
        if (mode === 'trash-expiry') {
          expiredVisible = false;
          restoreAttempts.push(503);
          return route.fulfill({status:503,json:{code:'SERVER_ERROR'}});
        }
        restoreAttempts.push(204);
        return route.fulfill({status:204});
      }
      list=[file('added',meeting)];
      return reply(list[0]);
    }
    return route.fulfill({status:fixture[path]?200:404,json:fixture[path]??{}});
  });
  const panel = page.locator('.catalog-panel').filter({has:page.locator('.file-title')}).first();
  const ai = page.locator('.ai-workbench');
  const rendered = async name => {
    await panel.getByText(name+'.txt',{exact:true}).waitFor();
    await ai.getByRole('checkbox',{name:name+'.txt'}).waitFor();
  };
  const absent = async name => assert.equal((await page.locator('body').innerHTML()).includes(name+'.txt'),false);
  const frames = () => page.evaluate(() => new Promise(done => requestAnimationFrame(()=>requestAnimationFrame(done))));
  const trashToggle = panel.getByRole('button',{name:'휴지통',exact:true});
  const bin = panel.getByRole('region',{name:'파일 휴지통'});
  await page.goto(origin+(meeting?room.slice(4):'/today'));
  await Promise.race([initial.promise, page.waitForTimeout(5000).then(()=>{throw Error('No file request')})]);
  if (mode==='cancel-ai') {
    await page.setViewportSize({width:390,height:850});
    await frames();
    pending.resolve();
    await panel.getByText('first.txt',{exact:true}).waitFor({state:'attached'});
    assert.equal(await ai.getByText('first.txt',{exact:true}).count(),0);
    assert.deepEqual(reads,['first']);
    await page.setViewportSize({width:1280,height:850});
    await rendered('first');
    assert.deepEqual(reads,['first','first']);
  } else if (mode==='switch' || mode==='trash-switch') {
    if (mode === 'trash-switch') {
      await rendered('first');
      await Promise.all([page.waitForRequest(r => new URL(r.url()).pathname === '/api/files/trash'), trashToggle.click()]);
    }
    actor=other;
    list=[file('second',false)];
    await page.evaluate(()=>dispatchEvent(new StorageEvent('storage',{key:'shareroom:session-changed'})));
    await rendered('second');
    pending.resolve();
    await frames();
    await absent('first');
    assert.equal(await bin.count(),0);
    assert.deepEqual(reads,['first','first']);
  } else if (mode==='failure') {
    await panel.getByText('연결을 확인하고 다시 시도해 주세요.').waitFor();
    await ai.getByText('연결을 확인하고 다시 시도해 주세요.').waitFor();
    await absent('first');
    assert.deepEqual(reads,['first']);
    await panel.getByRole('button',{name:/다시/}).click();
    await rendered('first');
    assert.equal(await ai.getByText('연결을 확인하고 다시 시도해 주세요.').count(),0);
    assert.deepEqual(reads,['first','first']);
  } else {
    await rendered('first');
    await frames();
    assert.deepEqual(reads,baseline?['first','first']:['first']);
    if (!baseline && meeting) {
      denied=true;
      await panel.getByRole('button',{name:'첨부 새로고침'}).click();
      await panel.getByText('이 작업을 할 권한이 없어요.').waitFor();
      await absent('first');
      denied=false;
      list=[file('restored',true)];
      await panel.getByRole('button',{name:'첨부 새로고침'}).click();
      await rendered('restored');
      assert.equal(await ai.getByText('이 작업을 할 권한이 없어요.').count(),0);
      assert.deepEqual(reads,['first','first','first']);
    }
    if (mode === 'trash' || mode === 'trash-expiry') {
      await panel.getByRole('button',{name:'first.txt 첨부 철회'}).click();
      await page.getByRole('dialog').getByRole('button',{name:'첨부 철회'}).click();
      await panel.getByText('첨부를 철회했어요.').waitFor();
      await ai.getByRole('checkbox',{name:'first.txt'}).waitFor({state:'hidden'});
      assert.deepEqual(trashReads,[]);
      await trashToggle.click();
      if (mode === 'trash') await bin.getByRole('button',{name:'목록 다시 불러오기'}).click();
      await bin.getByRole('button',{name:'더 보기'}).click();
      const recover = async name => {
        await bin.getByRole('button',{name:name+'.txt 복구',exact:true}).click();
        const dialog = page.getByRole('dialog',{name:'이 파일을 복구할까요?'});
        assert.doesNotMatch(await dialog.innerText(), /팀원/);
        await dialog.getByRole('button',{name:'복구하기'}).click();
        await dialog.waitFor({state:'hidden'});
      };
      if (mode === 'trash-expiry') {
        const prior = bin.getByRole('button',{name:'prior.txt 복구'});
        await prior.click();
        const open = page.getByRole('dialog',{name:'이 파일을 복구할까요?'});
        await open.waitFor();
        await page.clock.fastForward(31_000);
        await open.waitFor({state:'hidden'});
        await bin.getByText('복구 기한 만료').waitFor();
        assert.ok(await prior.isDisabled());
        assert.deepEqual(restoreAttempts,[]);
        assert.deepEqual(trashReads,['start','first'], 'no polling for the countdown');
        // The server restored the file, but the response was lost. Reconcile without replay.
        await recover('first');
        await bin.getByText(/복구 결과를 확인하지 못했어요/).waitFor();
        await bin.getByText('복구할 수 있는 파일이 없어요.').waitFor();
        await bin.getByRole('button',{name:'파일 목록으로'}).click();
        await rendered('first');
        assert.deepEqual(restoreAttempts,[503]);
        assert.deepEqual(writes,['DELETE','POST']);
      } else {
        await recover('prior');
        await bin.getByText(/복구할 수 없어요/).waitFor();
        await bin.getByRole('button',{name:'first.txt 복구'}).waitFor();
        await absent('prior');
        assert.deepEqual(restoreAttempts,[404]);
        await recover('first');
        await bin.getByText(/복구할 수 없어요/).waitFor();
        await bin.getByRole('button',{name:'first.txt 복구'}).waitFor();
        assert.deepEqual(restoreAttempts,[404,409]);
        await recover('first');
        await bin.waitFor({state:'hidden'});
        await rendered('first');
        assert.deepEqual(restoreAttempts,[404,409,204]);
        await trashToggle.click();
        await bin.getByText('복구할 수 있는 파일이 없어요.').waitFor();
        assert.deepEqual(trashReads,['start','start','first','start','start','start']);
        assert.deepEqual(writes,['DELETE','POST','POST','POST']);
      }
    }
    if (!baseline && mode==='today') {
      await panel.getByRole('button',{name:'더 보기'}).click();
      await panel.getByText('older.txt',{exact:true}).waitFor();
      assert.deepEqual(reads,['first','more']);
      await panel.getByRole('button',{name:'first.txt 첨부 철회'}).click();
      const revoke = page.getByRole('dialog', { name: '이 첨부를 철회할까요?' });
      await revoke.getByText('first.txt', { exact: true }).waitFor();
      const warning = await revoke.innerText();
      assert.match(warning, /30일.*영구 삭제/);
      assert.match(warning, /휴지통.*복구/);
      assert.doesNotMatch(warning, /다른 회차|팀장/);
      await revoke.getByRole('button',{name:'첨부 철회'}).click();
      await panel.getByText('첨부를 철회했어요.').waitFor();
      await frames();
      await absent('first');
      await panel.getByRole('button',{name:'파일 첨부',exact:true}).click();
      await panel.locator('input[type=file]').setInputFiles({name:'added.txt',mimeType:'text/plain',buffer:Buffer.from('fixture')});
      await panel.getByRole('button',{name:'업로드',exact:true}).click();
      await rendered('added');
      assert.deepEqual(reads,['first','more','first','first']);
      assert.deepEqual(writes,['DELETE','POST']);
    }
  }
  assert.deepEqual(errors,[]);
  if (!mode.startsWith('trash')) assert.deepEqual(trashReads,[]);
  console.log(JSON.stringify({mode,baseline,reads,writes,trashReads,restoreAttempts}));
  await page.close();
}

try {
  const modes = baseline ? ['today','meeting'] : ['today','cancel-ai','meeting','failure','switch','trash','trash-switch','trash-expiry'];
  for (const mode of modes) await run(mode);
} finally {await browser.close();}
