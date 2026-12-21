// node scripts/voice-flow-smoke.mjs <playwright-core/index.mjs> <output directory>
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { setTimeout as wait } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const output = resolve(process.argv[3]);
const origin = 'https://qa.invalid';
const me = '11111111-1111-4111-8111-111111111111', peer = '22222222-2222-4222-8222-222222222222';
const data = {
  '/api/csrf': { token:'fixture', headerName:'X-CSRF-TOKEN' },
  '/api/me': { id:me, displayName:'지우', timeZone:'Asia/Seoul', today:'2026-12-22' },
  '/api/inbox/unread-count': { viewer:me, notices:0, interactions:0 },
  '/api/friends': { viewer:me, items:[{ id:peer, displayName:'민서', status:'FRIEND', note:null }] },
  ['/api/friends/'+peer+'/chat']: { viewer:me, items:[], nextCursor:null },
};
const transcriptText = '월요일 일곱 시에 보자', fieldSuggestion = '월요일 7시에 만나요.';
const jobs = '/api/ai/jobs', id = '33333333-3333-4333-8333-333333333333';
const posts = [], errors = [];
let reads = 0, original;
const browser = await chromium.launch({ channel:'chrome', args:['--use-fake-device-for-media-stream'] });
try {
  const tab = await browser.newPage({ viewport:{width:360,height:780}, hasTouch:true, serviceWorkers:'block' });
  tab.setDefaultTimeout(8500);
  await tab.context().grantPermissions(['microphone'], {origin});
  await tab.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
  tab.on('pageerror', e => errors.push(e.message));
  await tab.route('**/*', route => {
    const req = route.request(), url = new URL(req.url()), path = url.pathname;
    if (url.origin !== origin) return route.abort();
    if (req.isNavigationRequest()) return route.fulfill({path:resolve('frontend/dist/index.html')});
    if (path.startsWith('/assets/') || path === '/icons/wordmark.svg')
      return route.fulfill({path:resolve('frontend/dist',path.slice(1))});
    if (path.endsWith('/events')) return route.fulfill({contentType:'text/event-stream',body:'event: ready\ndata: {}\n\n'});
    if (req.method() === 'POST') {
      if (path.startsWith('/api/interactions/read-chat/')) return route.fulfill({status:204});
      posts.push(path);
      if (path === jobs+'/'+id+'/retry') {
        assert.deepEqual(req.postDataJSON(), {});
        assert.ok(req.headers()['idempotency-key']);
        if (posts.length===4) return route.fulfill({status:429,headers:{'Retry-After':'17'},json:{code:'RATE_LIMITED'}});
        if (posts.length===5) return route.fulfill({status:503,headers:{'Retry-After':'60'},json:{code:'AI_PAUSED'}});
        return route.fulfill({status:202,json:{id,status:'REVIEW',result:{transcriptText,fieldSuggestion}}});
      }
      if (path !== jobs) return route.fulfill({status:400});
      const body = req.postDataJSON();
      assert.equal(body.kind,'PERSONAL_AUDIO');
      assert.equal(body.externalConsent,true);
      assert.ok(body.audio?.startsWith('data:audio/') && body.audio.length > 100);
      if (posts.length===3)
        return route.fulfill({status:202,json:{id,status:'FAILED',errorCode:'PROVIDER_UNKNOWN'}});
      if (posts.length === 1) assert.ok(body.audio === original,'submitted the retained recording');
      return route.fulfill({status:202,json:posts.length === 1 ? {id,status:'RUNNING'} :
        {id,status:'REVIEW',result:{transcriptText,fieldSuggestion:''}}});
    }
    if (path === jobs+'/'+id+'/status' && req.method() === 'GET') {
      if (++reads === 1) return route.fulfill({status:503,json:{code:'SERVER_ERROR'}});
      return route.fulfill({json:{status:'REVIEW',inputDeleted:false}});
    }
    if (path === jobs+'/'+id && req.method() === 'GET') {
      assert.equal(reads, 2, 'do not read the recording before the status reaches REVIEW');
      reads++;
      return route.fulfill({json:{id,status:'REVIEW',result:{transcriptText,fieldSuggestion}}});
    }
    return route.fulfill({status:data[path]?200:404,json:data[path]??{}});
  });

  const button = name => tab.getByRole('button',{name,exact:true});
  const dialog = tab.locator('dialog.field-assist[open]');
  const audio = dialog.locator('audio[controls]');
  const result = dialog.getByRole('textbox',{name:'입력할 문장',exact:true});
  const editor = tab.getByLabel('채팅 메시지');
  const shot = async name => {
    assert.ok(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth + 1),name+' overflows');
    await tab.screenshot({path:resolve(output,name+'-360.png')});
  };
  async function record(first) {
    await button('받아쓰기 · AI').click();
    await button('녹음 시작').click();
    await button('녹음 마치기').waitFor();
    if (first) {
      await dialog.getByRole('timer').filter({hasText:/00:0[1-9]/}).waitFor();
      await shot('recording');
    } else await wait(500); // Let the fake microphone produce an audio chunk.
    await button('녹음 마치기').click();
    await audio.waitFor();
    await button('녹음 버리기').waitFor();
    await button('동의하고 받아쓰기').waitFor();
    assert.equal(await dialog.getByRole('checkbox').count(),0);
  }

  await tab.goto(origin+'/friends');
  await tab.locator('.friend-contact').first().click();
  // Let the browser grant permission after the user has cancelled in the dialog.
  await tab.evaluate(() => {
    const devices = navigator.mediaDevices;
    const capture = devices.getUserMedia.bind(devices);
    devices.getUserMedia = () => new Promise(resolve => {
      window.grantLater = async () => {
        delete devices.getUserMedia;
        window.lateStream = await capture({audio:true});
        resolve(window.lateStream);
      };
    });
  });
  await button('받아쓰기 · AI').click();
  await button('녹음 시작').click();
  await button('취소').click();
  await tab.evaluate(() => window.grantLater());
  await tab.waitForFunction(() => window.lateStream.getAudioTracks().every(t => t.readyState === 'ended'));
  assert.equal(await audio.count(),0);
  await button('닫기').click();
  console.log('PASS late microphone permission releases its track');
  await record(true);
  await shot('recorded');
  original = await audio.getAttribute('src');
  assert.ok(original);
  for (const exit of [() => button('닫기').click(), () => tab.keyboard.press('Escape')]) {
    await exit();
    await button('계속 편집').click();
    await audio.waitFor();
    assert.ok(await audio.getAttribute('src') === original,'closing cancelled without losing audio');
  }
  await button('다시 녹음').click();
  await button('녹음 취소').click();
  await audio.waitFor();
  assert.ok(await audio.getAttribute('src') === original,'re-record cancelled without losing audio');
  assert.deepEqual(posts,[],'no upload before consent');
  await button('동의하고 받아쓰기').click();
  await button('결과 다시 확인').waitFor();
  await shot('recovery');
  assert.equal(reads,1);
  await button('결과 다시 확인').click();
  await result.waitFor();
  assert.equal(reads,3);
  assert.deepEqual(posts,[jobs],'retry reads the same job without uploading again');
  await shot('review');
  await button('받아쓴 원문').click();
  assert.equal(await result.inputValue(),transcriptText);
  await result.fill('월요일 저녁에 보자');
  await button('정리한 문장').click();
  assert.equal(await result.inputValue(),fieldSuggestion);
  const edited = '월요일 7시에 역에서 만나요.';
  await result.fill(edited);
  await button('받아쓴 원문').click();
  assert.equal(await result.inputValue(),'월요일 저녁에 보자');
  await button('정리한 문장').click();
  assert.equal(await result.inputValue(),edited);
  await dialog.getByText('녹음 다시 듣기').click();
  await audio.waitFor();
  assert.ok(await audio.getAttribute('src') === original,'review replays the original');
  await shot('playback');
  assert.equal(await editor.inputValue(),'');
  await button('입력칸에 넣기').click();
  await dialog.waitFor({state:'hidden'});
  assert.equal(await editor.inputValue(),edited);
  assert.deepEqual(posts,[jobs],'editing and applying must not send chat');
  console.log('PASS voice consent, cancel, recovery, review and draft only');

  await editor.fill('');
  await record(false);
  assert.deepEqual(posts,[jobs]);
  await button('동의하고 받아쓰기').click();
  assert.equal(await result.inputValue(),transcriptText);
  await button('입력칸에 넣기').click();
  await dialog.waitFor({state:'hidden'});
  assert.equal(await editor.inputValue(),transcriptText);
  assert.deepEqual(posts,[jobs,jobs]);
  assert.equal(reads,3);
  await editor.fill('');
  await record(false);
  await button('닫기').click();
  await button('버리고 닫기').click();
  await dialog.waitFor({state:'hidden'});
  assert.equal(await editor.inputValue(),'');
  assert.deepEqual(posts,[jobs,jobs]);
  assert.deepEqual(errors,[]);
  console.log('PASS transcript fallback, discard without upload');
  await record(false);
  await button('동의하고 받아쓰기').click();
  await dialog.getByText(/사용량이 추가될 수 있어요/).waitFor();
  assert.deepEqual(posts,[jobs,jobs,jobs]);
  await button('동의하고 받아쓰기').click();
  await dialog.getByText(/17초 후/).waitFor();
  await button('동의하고 받아쓰기').click();
  await dialog.getByText(/점검하고 있어요.*60초 후/).waitFor();
  assert.equal(posts.length,5);
  await button('동의하고 받아쓰기').click();
  await result.waitFor();
  assert.deepEqual(posts.slice(3),Array(3).fill(jobs+'/'+id+'/retry'));
  assert.deepEqual(errors,[]);
  console.log('PASS unknown outcome warning, 429 delay, 503 pause and explicit retry on original job without audio');
} finally { await browser.close(); }
