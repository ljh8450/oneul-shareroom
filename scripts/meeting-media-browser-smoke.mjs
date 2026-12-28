import assert from 'node:assert/strict';
import { createHmac, randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const panel = tab => tab.getByRole('region', { name: '회차 통화', exact: true });
const click = (tab, label) => panel(tab).getByRole('button', { name: label, exact: true }).click();

export async function instrument(tab, address) {
  await tab.context().grantPermissions(['camera', 'microphone'], { origin: address });
  await tab.addInitScript(origin => {
    if (window.location.origin !== origin) return;
    window.testMedia = { tracks: [], pcs: [], iceErrors: [] };
    const state = window.testMedia;
    const devices = navigator.mediaDevices;
    const native = devices.getUserMedia.bind(devices);
    devices.getUserMedia = async constraints => {
      if (constraints.video && state.cameraError) throw new DOMException('fixture', state.cameraError);
      const stream = await native(constraints);
      state.tracks.push(...stream.getTracks());
      if (constraints.video && state.delayCamera) await new Promise(resolve => { state.releaseCamera = resolve; });
      return stream;
    };
    devices.getDisplayMedia = async () => {
      if (state.denyScreen) throw new DOMException('fixture', 'NotAllowedError');
      const canvas = document.createElement('canvas');
      canvas.width = 640; canvas.height = 360;
      const ctx = canvas.getContext('2d');
      let frame = 0;
      const draw = () => {
        ctx.fillStyle = '#294064'; ctx.fillRect(0, 0, 640, 360);
        ctx.fillStyle = 'white'; ctx.font = '32px sans-serif'; ctx.fillText('공유 화면 ' + frame++, 64, 160);
      };
      draw();
      const stream = canvas.captureStream(10);
      const [track] = stream.getVideoTracks();
      state.screenTrack = track;
      const timer = setInterval(() => { if (track.readyState === 'ended') clearInterval(timer); else draw(); }, 100);
      state.tracks.push(track);
      return stream;
    };
    if (sessionStorage.getItem('qa-no-display-media')) devices.getDisplayMedia = undefined;
    const RTC = window.RTCPeerConnection;
    window.RTCPeerConnection = class extends RTC {
      constructor(config) {
        super(config);
        state.pcs.push(this);
        this.addEventListener('icecandidateerror', event => state.iceErrors.push([event.errorCode, event.errorText]));
      }
    };
  }, address);
}

async function packets(tab, source) {
  return tab.evaluate(async source => {
    const pc = window.testMedia.pcs.findLast(p => p.connectionState === 'connected');
    if (!pc) return 0;
    const receiver = pc.getTransceivers()[['microphone', 'camera', 'screen'].indexOf(source)]?.receiver;
    if (!receiver) return 0;
    for (const stat of (await receiver.getStats()).values()) {
      if (stat.type === 'inbound-rtp') return source === 'microphone' ? (stat.totalSamplesReceived || 0) : (stat.framesDecoded || 0);
    }
    return 0;
  }, source);
}

export async function flowing(tab, source) {
  const before = await packets(tab, source);
  // Packet counters must advance after each media change.
  const deadline = Date.now() + 32000;
  while (Date.now() < deadline) {
    if (await packets(tab, source) > before) return;
    await new Promise(resolve => setTimeout(resolve, 150));
  }
  const state = await tab.evaluate(() => ({ room: document.querySelector('[aria-label="회차 통화"]')?.textContent,
    iceErrors: window.testMedia.iceErrors,
    links: window.testMedia.pcs.map(p => [p.connectionState, p.signalingState, p.iceConnectionState,
      p.iceGatheringState, p.localDescription?.sdp.includes('typ relay'), p.remoteDescription?.sdp.includes('typ relay')]) }));
  assert.fail('No new inbound ' + source + ' packets/frames: ' + JSON.stringify(state));
}

export async function stopped(tab) {
  await tab.waitForFunction(() => window.testMedia.tracks.every(track => track.readyState === 'ended')
    && window.testMedia.pcs.every(pc => pc.connectionState === 'closed'));
}

export async function exerciseMeetingMedia({ page, signIn, address, output }) {
  const accounts = await Promise.all(['repeat-a', 'repeat-b', 'repeat-f'].map(async (account, n) => {
    const tab = await page(n ? { width: 390, height: 844 } : { width: 1440, height: 900 });
    await instrument(tab, address);
    await tab.goto(address + '/teams');
    await signIn(tab, account);
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    return tab;
  }));
  const [a, b, outsider] = accounts;
  async function api(tab, path, method, data, status, key) {
    const csrf = await (await tab.request.get(address + '/api/csrf')).json();
    const headers = { 'X-CSRF-TOKEN': csrf.token };
    if (key) headers['Idempotency-Key'] = key;
    const response = await tab.request.fetch(address + path, { method, headers, data });
    assert.equal(response.status(), status, method + ' ' + path + ' ' + (await response.text()).slice(0, 120));
    return status === 204 ? null : response.json();
  }
  const team = await api(a, '/api/teams', 'POST', { name: '미디어 인수 팀' }, 201, randomUUID());
  const teamPath = '/api/teams/' + team.id;
  async function invite() {
    const { inviteUrl } = await api(a, teamPath + '/invitations', 'POST', undefined, 201);
    await api(b, '/api/invitations/accept', 'POST', { token: new URLSearchParams(new URL(inviteUrl).hash.slice(1)).get('token') }, 200);
  }
  await invite();
  const get = async (tab, path) => (await tab.request.get(address + path)).json();
  const both = fn => Promise.all([a, b].map(fn));
  const button = (tab, name) => tab.getByRole('button', {name, exact:true});
  async function instant(path, label) {
    await api(outsider, '/api' + path + '/media-session', 'POST', undefined, 404, randomUUID());
    await both(async tab => {
      await tab.goto(address + (path.startsWith('/friends/') ? '/friends' : path));
      if (path.startsWith('/friends/')) await tab.locator('.friend-contact').first().click();
      await button(tab,label).click();
      await button(tab,label + ' 참여').click();
      await button(tab,'마이크 켜기').click();
    });
    await both(tab => flowing(tab,'microphone'));
    await b.locator('.instant-room').screenshot({path:resolve(output,label.replace(':','-')+'.png')});
    await both(tab => button(tab,'통화 나가기').click());
    await both(stopped);
  }
  await instant(teamPath.slice(4), '팀 바로 통화');
  assert.equal((await get(a,teamPath+'/meetings')).current,null);
  await api(a,'/api/friends','POST',{accountId:(await get(b,'/api/me')).id},204);
  const interactions = async tab => (await get(tab,'/api/interactions')).items;
  assert.deepEqual((await interactions(b)).map(x=>x.kind),['FRIEND_REQUEST']);
  assert.equal((await interactions(a)).length,0);
  const friend = '/friends/' + (await get(b,'/api/friends')).items[0].id;
  await api(a, '/api' + friend + '/media-session', 'POST', undefined, 404, randomUUID());
  await api(b,'/api'+friend+'/accept','POST',undefined,204);
  await instant(friend, '1:1 통화');
  assert.deepEqual((await interactions(a)).map(x=>x.kind),['FRIEND_ACCEPTED']);
  assert.equal((await interactions(b)).length,0);
  const chatKey = randomUUID();
  for (let n=0;n<2;n++) await api(a,'/api'+friend+'/chat','POST',{body:'테스트 원문'},204,chatKey);
  assert.deepEqual((await interactions(a)).map(x=>x.kind),['FRIEND_ACCEPTED']);
  const received = await interactions(b);
  assert.equal(received.length,1);
  assert.equal(received[0].kind,'FRIEND');
  assert.ok(!JSON.stringify(received).includes('테스트 원문'));
  const readPath = '/api/interactions/'+received[0].id+'/read/'+received[0].eventId;
  await api(outsider,readPath,'POST',undefined,404);
  await b.goto(address+'/inbox');
  await button(b,'친구 채팅 열기').click();
  await button(b,'1:1 통화').waitFor();
  assert.equal((await interactions(b))[0].unread,false);
  await api(a,'/api'+friend+'?accepted=true','DELETE',undefined,204);
  await api(b, '/api' + friend + '/media-session', 'POST', undefined, 404, randomUUID());
  assert.equal((await interactions(b)).length,0);
  await api(a,teamPath+'/chat','POST',{body:'팀 채팅 원문'},204,randomUUID());
  const target = (await get(b,teamPath)).members.find(m=>m.role==='MEMBER').membershipId;
  const cheer = {action:'cheer',target,phrase:'응원해요'};
  const cheerKey = randomUUID();
  for (let n=0;n<2;n++) await api(a,teamPath+'/board','POST',cheer,204,cheerKey);
  await api(a,teamPath+'/board','POST',cheer,409,randomUUID());
  assert.deepEqual((await interactions(b)).map(x=>x.kind),['CHEER','TEAM']);
  await b.goto(address+'/inbox');
  await button(b,'응원 열기').waitFor();
  await b.screenshot({path:resolve(output,'interaction-inbox.png')});
  await button(b,'응원 열기').click();
  await b.getByRole('button', {name: '받은 응원 1'}).waitFor();
  await new Promise(r=>setTimeout(r,3100));
  await api(a,teamPath+'/board','POST',cheer,204,randomUUID());
  assert.equal((await get(b,teamPath+'/board')).cheers.length,2);
  assert.equal((await interactions(a)).length,0);
  console.log('PASS #187 #188 retry, cooldown, inbox, deep links, recipient only');
  console.log('PASS #183 team and friend audio without schedule, outsider, pending and revoked access');
  const scratch = await api(a,'/api/teams','POST',{name:'일정 검증'},201,randomUUID());
  const meetings = '/api/teams/'+scratch.id+'/meetings';
  const draft = {title:'지금 회차',startsAt:'NOW',callUrl:null,preparations:[]};
  const started = await api(a,meetings,'POST',draft,201);
  assert.equal(started.status,'SCHEDULED');
  assert.ok(Math.abs(Date.now() - Date.parse(started.startsAt)) < 30000);
  const deferred = await api(a,meetings+'/'+started.id+'/schedule','PUT',
    {startsAt:null,callUrl:null,expectedVersion:started.version},200);
  assert.equal(deferred.status,'UNSCHEDULED');
  const confirmed = await api(a,meetings+'/'+started.id+'/schedule','PUT',
    {startsAt:'NOW',callUrl:null,expectedVersion:deferred.version},200);
  assert.equal(confirmed.id,started.id);
  assert.equal(confirmed.status,'SCHEDULED');
  console.log('PASS #182 NOW to unscheduled and back');
  const { id } = await api(a, teamPath + '/meetings', 'POST', { title: '통화 검증', startsAt: null, callUrl: null, preparations: [] }, 201);
  const room = teamPath + '/meetings/' + id;
  await api(a, room + '/materials', 'POST', { title: '통화 중 회차 자료', kind: 'REFERENCE',
    url: 'https://example.org/media-fixture' }, 201, randomUUID());
  const media = room + '/media-session';
  await api(outsider, media, 'POST', undefined, 404, randomUUID());
  const memberId = (await (await b.request.get(address + '/api/me')).json()).id;
  const membership = (await (await b.request.get(address + teamPath)).json()).members.find(m => m.accountId === memberId);

  const ids = new Map();
  for (const tab of [a, b]) {
    tab.on('response', async response => {
      if (response.ok() && response.request().method() === 'POST' && new URL(response.url()).pathname === media)
        ids.set(tab, (await response.json()).selfId);
    });
    await tab.goto(address + room.slice(4) + '#live-stage');
    const admission = tab.waitForResponse(response => new URL(response.url()).pathname === media && response.request().method() === 'POST');
    await click(tab, '통화 입장');
    const { ice } = await (await admission).json();
    if (process.env.SHAREROOM_MEDIA_RELAY_ONLY === 'true') {
      assert.equal(ice.iceTransportPolicy, 'relay');
      const server = ice.iceServers.find(s => s.urls.includes(process.env.SHAREROOM_MEDIA_TURN_URLS));
      assert.ok(server, 'configured fixture TURN URI');
      const expected = createHmac('sha1', process.env.SHAREROOM_MEDIA_TURN_SECRET).update(server.username).digest('base64');
      assert.ok(server.credential === expected, 'TURN credential signature');
      assert.ok(Number(server.username.split(':')[0]) > Date.now() / 1000, 'TURN credential lifetime');
    }
    await panel(tab).getByText(/내 카메라 꺼짐/).waitFor();
    assert.equal(await tab.evaluate(() => window.testMedia.tracks.length), 0);
  }
  const aLease = media + '/' + ids.get(a);
  for (const tab of [a,b]) tab.on('response', response => {
    const url = new URL(response.url());
    if (url.pathname.startsWith(media) && response.status() >= 400)
      console.log('Media response',response.request().method(),url.pathname.slice(media.length).replace(/[0-9a-f-]{36}/g,'{peer}'),response.status());
  });
  await api(b, aLease + '/sync', 'POST', undefined, 404);
  await api(outsider, aLease + '/sources/CAMERA', 'PUT', { enabled: true }, 404);
  await Promise.all([click(a, '마이크 켜기'), click(b, '마이크 켜기')]);
  await Promise.all([flowing(a, 'microphone'), flowing(b, 'microphone')]);
  const candidates = await Promise.all([a, b].map(tab => tab.evaluate(async () => {
    const pc = window.testMedia.pcs.find(p => p.connectionState === 'connected');
    const stats = await pc.getStats();
    const transport = [...stats.values()].find(s => s.type === 'transport' && s.selectedCandidatePairId);
    const pair = stats.get(transport.selectedCandidatePairId);
    return [stats.get(pair.localCandidateId).candidateType, stats.get(pair.remoteCandidateId).candidateType];
  })));
  if (process.env.SHAREROOM_MEDIA_RELAY_ONLY === 'true') assert.deepEqual(candidates, [['relay', 'relay'], ['relay', 'relay']]);
  console.log('PASS #54 selected ICE routes ' + JSON.stringify(candidates));
  await b.route('**/sources/MICROPHONE', route => route.fulfill({ status: 503 }), { times: 1 });
  await click(b, '마이크 끄기');
  await flowing(b, 'microphone');
  assert.equal(await b.evaluate(() => window.testMedia.tracks.find(t => t.kind === 'audio').enabled), false);
  await b.waitForFunction(() => [...document.querySelectorAll('audio[data-meeting-audio]')].some(el => !el.paused && el.currentTime > 0));
  await panel(a).getByText(/마이크 꺼짐/).waitFor();
  await panel(b).screenshot({path:resolve(output,'call-muted.png')});
  let release;
  const hold = new Promise(resolve => { release = resolve; });
  const enabledRequest = b.waitForRequest(req => req.url().endsWith('/sources/MICROPHONE') && req.postDataJSON().enabled);
  await b.route('**/sources/MICROPHONE', async route => { await hold; await route.continue(); }, { times:1 });
  await click(b,'마이크 켜기');
  await enabledRequest;
  const silenced = b.waitForResponse(r => r.url().endsWith('/sources/MICROPHONE') && !r.request().postDataJSON().enabled && r.ok());
  try {
    await click(b,'마이크 끄기');
    assert.equal(await b.evaluate(() => window.testMedia.tracks.find(t => t.kind === 'audio').enabled), false);
  } finally { release(); }
  await silenced;
  await flowing(b,'microphone');
  console.log('PASS #180 local mute while previous microphone update is pending');
  await click(b, '마이크 켜기');
  await flowing(a, 'microphone');
  await click(b, '마이크 끄기');
  await flowing(b, 'microphone');
  await click(b, '마이크 켜기');
  await flowing(a, 'microphone');
  console.log('PASS #180 inbound audio while muted and 503 recovery');
  console.log('PASS #54 silent entry, bidirectional WebRTC audio and mic control, session-bound media access');

  for (const [error, advice] of [['NotAllowedError', /권한을 허용/], ['NotFoundError', /장치를 찾을 수 없어요/]]) {
    await b.evaluate(error => { window.testMedia.cameraError = error; }, error);
    await click(b, '카메라 켜기');
    await panel(b).getByRole('status').filter({ hasText: advice }).waitFor();
    await flowing(a, 'microphone');
    await b.getByRole('button', { name: '자료', exact: true }).click();
    await b.getByRole('link', { name: '통화 중 회차 자료 원문 열기 (새 탭)' }).waitFor();
    await b.getByRole('button', { name: '통화 중 · 통화로 돌아가기' }).click();
    await Promise.all([a,b].map(tab => click(tab, '통화 채팅 열기')));
    const chat = b.getByRole('region', { name: '회차 채팅' });
    const message = error === 'NotAllowedError' ? '카메라 없이 참여할게요. 목소리는 잘 들려요!' : '발표 자료도 잘 보여요.';
    await chat.getByLabel('채팅 메시지').fill(message);
    await chat.getByRole('button', { name: '채팅 보내기' }).click();
    await a.getByRole('region', { name: '회차 채팅' }).getByText(message, { exact: true }).waitFor();
    await flowing(a, 'microphone');
    if (error === 'NotAllowedError') {
      for (const tab of [a,b]) {
        const controls = await tab.locator('.meeting-call .call-controls > *').evaluateAll(buttons =>
          buttons.map(button=>[button.offsetWidth,button.offsetHeight]));
        assert.equal(controls.length,4);
        assert.ok(controls.every(size=>size.every((v,i)=>v>=44 && Math.abs(v-controls[0][i])<2)));
      }
      const area = await panel(a).locator('.call-controls').boundingBox();
      assert.ok(area.y>=0 && area.y+area.height<=a.viewportSize().height);
      assert.ok(area.x+area.width<(await a.locator('.chat-thread').boundingBox()).x);
      const cards = await a.locator('.meeting-coordination-grid .view-panel > .team-card').evaluateAll(els=>els.map(e=>[e.offsetWidth,e.offsetHeight]));
      assert.equal(cards.length,2);
      assert.ok(cards[0].every((v,i)=>Math.abs(v-cards[1][i])<2));
      await a.screenshot({ path: resolve(output, 'call-chat-desktop.png') });
      await b.screenshot({ path: resolve(output, 'call-chat-mobile.png') });
    }
    await Promise.all([a,b].map(tab => tab.getByRole('button', { name: '채팅 닫기' }).click()));
  }
  await b.evaluate(() => { window.testMedia.cameraError = null; });
  await Promise.all([click(a, '카메라 켜기'), click(b, '카메라 켜기')]);
  await Promise.all([flowing(a, 'camera'), flowing(b, 'camera')]);
  await a.evaluate(() => { window.testMedia.denyScreen = true; });
  await click(a, '화면 공유 시작');
  await panel(a).getByRole('status').filter({ hasText: /권한을 허용/ }).waitFor();
  await a.evaluate(() => { window.testMedia.denyScreen = false; });
  await click(a, '화면 공유 시작');
  await flowing(b, 'screen');
  await panel(b).locator('video[aria-label$="공유 화면"]').waitFor();
  assert.equal(await panel(b).getByRole('button', { name: '화면 공유 시작' }).isEnabled(), true);
  await panel(b).getByText(/님이 화면을 공유하고 있어요/).waitFor();
  await panel(b).screenshot({ path: resolve(output, '54-camera-and-screen-mobile.png') });
  await click(b, '화면 공유 시작');
  await Promise.all([flowing(a, 'screen'), flowing(b, 'screen')]);
  for (const tab of [a, b]) {
    await panel(tab).locator('video[aria-label$="공유 화면"]').nth(1).waitFor();
    assert.equal(await panel(tab).locator('video').count(), 4);
  }
  await click(b, '화면 공유 중지');
  await panel(a).locator('video[aria-label$="공유 화면"]').nth(1).waitFor({ state: 'detached' });
  await click(a, '카메라 끄기');
  await panel(b).locator('video[aria-label$=" 카메라"]').waitFor({ state: 'detached' });
  await Promise.all([flowing(b, 'screen'), flowing(b, 'microphone')]);
  await b.evaluate(() => {
    const track = window.testMedia.tracks.find(t => t.kind === 'video' && t.readyState === 'live');
    track.stop(); track.dispatchEvent(new Event('ended'));
  });
  await panel(b).getByRole('status').filter({ hasText: /카메라 송출이 중단/ }).waitFor();
  await click(b, '카메라 켜기');
  await flowing(a, 'camera');
  await click(a, '화면 공유 중지');
  await panel(b).locator('video[aria-label$="공유 화면"]').waitFor({ state: 'detached' });
  await click(b, '화면 공유 시작');
  await flowing(a, 'screen');
  await b.evaluate(() => {
    const track = window.testMedia.screenTrack;
    track.stop();
    track.dispatchEvent(new Event('ended'));
  });
  await panel(b).getByText('화면 공유가 종료됐어요.').waitFor();
  await panel(a).locator('video[aria-label$="공유 화면"]').waitFor({ state: 'detached' });
  // Reopen the member's meeting in the capability state measured on the Galaxy.
  await click(b, '통화 나가기');
  await b.evaluate(() => sessionStorage.setItem('qa-no-display-media', '1'));
  await b.reload();
  const presentation = panel(b).getByRole('link', { name: '회차 자료 발표로 이동' });
  await presentation.click();
  assert.equal(await b.evaluate(() => document.activeElement?.id), 'meeting-presentation');
  // Simulate a server commit with a lost response on the first re-entry.
  const joins = [];
  const loseAdmission = async route => {
    const reply = await route.fetch();
    assert.equal(reply.status(),200);
    joins.push([route.request().headers()['idempotency-key'], (await reply.json()).selfId]);
    if (joins.length === 1) return route.fulfill({status:503,json:{}});
    return route.fulfill({response:reply});
  };
  await b.route(address + media,loseAdmission);
  await click(b, '통화 입장');
  await panel(b).getByRole('button', { name: '통화 나가기' }).waitFor();
  await b.unroute(address + media,loseAdmission);
  assert.equal(joins.length,2);
  assert.ok(joins[0][0] && joins[0][1]);
  assert.deepEqual(joins[1],joins[0]);
  await b.route('**/media-session/*/sync?after=*', route => route.fulfill({status:503,json:{}}), {times:1});
  console.log('PASS #180 idempotent re-entry after lost admission response');
  assert.equal(await panel(b).getByRole('button', { name: '화면 공유 시작' }).count(), 0);
  await click(a, '화면 공유 시작');
  await flowing(b, 'screen');
  const watchScreen = panel(b).getByRole('link', { name: '공유 화면 보기' });
  await watchScreen.waitFor();
  assert.equal(await panel(b).getByText(/통화에 입장하면/).count(), 0);
  await panel(a).getByRole('link', { name: '회차 자료 발표로 이동' }).waitFor();
  assert.deepEqual(await panel(b).locator('a[href^="#meeting-"]').allTextContents(),
    ['공유 화면 보기', '회차 자료 발표로 이동']);
  await watchScreen.click();
  assert.equal(await b.evaluate(() => document.activeElement?.id), 'meeting-shared-screen');
  await watchScreen.click();
  assert.equal(await b.evaluate(() => document.activeElement?.id), 'meeting-shared-screen');
  await panel(b).screenshot({ path: resolve(output, '102-screen-receiver-mobile.png') });
  await flowing(b, 'microphone');
  await click(a, '화면 공유 중지');
  await panel(b).getByRole('link', { name: '공유 화면 보기' }).waitFor({ state: 'detached' });
  console.log('PASS #102 capability fallback, slide and stream navigation, permission retry, OS stop and presenter handoff');
  console.log('PASS #54 permission and missing-device recovery, dual cameras, single presenter, independent screen/audio and device loss');

  await b.context().setOffline(true);
  await stopped(b);
  await b.context().setOffline(false);
  await click(b, '통화 입장');
  await panel(b).getByText(/내 카메라 꺼짐/).waitFor();
  await click(b, '카메라 켜기');
  await flowing(a, 'camera');
  await click(b, '통화 나가기');
  await stopped(b);
  await click(b, '통화 입장');
  await b.evaluate(() => { window.testMedia.delayCamera = true; });
  await click(b, '카메라 켜기');
  await b.waitForFunction(() => !!window.testMedia.releaseCamera);
  await click(b, '통화 나가기');
  await b.evaluate(() => { window.testMedia.releaseCamera(); window.testMedia.delayCamera = false; });
  await stopped(b);
  await click(b, '통화 입장');
  await click(b, '카메라 켜기');
  await flowing(a, 'camera');
  const revokedLease = media + '/' + ids.get(b);
  await api(a, teamPath + '/members/' + membership.membershipId, 'DELETE', undefined, 204);
  await stopped(b);
  assert.equal((await interactions(b)).length,0);
  await panel(a).getByText(/참가자 1명/).waitFor();
  await api(b, revokedLease + '/sync', 'POST', undefined, 404);
  await invite();
  await api(b, revokedLease + '/sync', 'POST', undefined, 404);
  await b.reload();
  await click(b, '통화 입장');
  await panel(b).getByText(/내 카메라 꺼짐/).waitFor();
  await click(b, '카메라 켜기');
  await flowing(a, 'camera');
  await api(a, room + '/finalize', 'POST', { expectedVersion: 1, summary: '통화 검증 완료',
    nextMeeting: { title: '다음 통화', startsAt: null, callUrl: null, materialIds: [], preparations: [] } }, 201, randomUUID());
  await Promise.all([stopped(a), stopped(b)]);
  await api(a, media, 'POST', undefined, 404, randomUUID());
  console.log('PASS #54 offline, re-entry camera off, late device permission, leave, revoked membership and finalized room stop media');
  await Promise.all(accounts.map(tab => tab.close()));
}
