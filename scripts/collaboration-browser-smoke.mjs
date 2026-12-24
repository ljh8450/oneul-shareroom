import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { exerciseFriendTeamInvite } from './friend-team-invite-smoke.mjs';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const field = (scope, name) => scope.getByLabel(name, { exact: true });
const region = (scope, name) => scope.getByRole('region', { name, exact: true });
const status = (scope, text) => scope.getByRole('status').filter({ hasText: text });

export async function exerciseCollaboration({ page, signIn, address, output }) {
  const [leader, member] = await Promise.all(['repeat-a', 'repeat-c'].map(async (account, index) => {
    const tab = await page(index ? { width: 390, height: 844 } : { width: 1440, height: 900 });
    await tab.goto(address + '/teams');
    await signIn(tab, account);
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    const welcome = region(tab, '첫 이용 안내');
    await welcome.waitFor();
    if (index) await button(welcome, '건너뛰기').click();
    else {
      await button(welcome, '이용 방법 보기').click();
      await button(tab, '업무와 응원').click();
      await tab.getByText('이번 주를 돌아봐요').waitFor();
      await button(tab, '닫기').click();
    }
    await tab.reload();
    await tab.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
    assert.equal((await (await tab.request.get(address + '/api/me')).json()).guidePending, false);
    assert.equal(await welcome.count(), 0);
    return tab;
  }));

  async function write(tab, path, method, data, expected, keyed = false) {
    const { token } = await (await tab.request.get(address + '/api/csrf')).json();
    const headers = { 'X-CSRF-TOKEN': token };
    if (keyed) headers['Idempotency-Key'] = randomUUID();
    const response = await tab.request.fetch(address + path, { method, data, headers });
    assert.equal(response.status(), expected, method + ' ' + path + ' ' + await response.text());
    return expected === 204 ? null : response.json();
  }

  console.log('PASS authenticated welcome, open, skip and reload');
  await member.goto(address+'/support');
  await button(member,'문의 내용 작성').click();
  await field(member,'문의 제목').fill('팀 없는 사용자');
  await field(member,'문의 내용').fill('로그인 문의');
  await button(member,'문의 보내기').click();
  await member.getByText(/문의를 접수했어요/).waitFor();
  await button(member,'내 문의').click();
  await member.getByText('팀 없는 사용자',{exact:true}).waitFor();
  const team = await write(leader, '/api/teams', 'POST', { name: '발표 협업 검증 팀' }, 201, true);
  const teamApi = '/api/teams/' + team.id;
  const invite = await write(leader, teamApi + '/invitations', 'POST', undefined, 201);
  const token = new URLSearchParams(new URL(invite.inviteUrl).hash.slice(1)).get('token');
  await write(member, '/api/invitations/accept', 'POST', { token }, 200);
  const meeting = await write(leader, teamApi + '/meetings', 'POST', {
    title: '프로젝트 발표 회차', startsAt: null, callUrl: null, preparations: [],
  }, 201);
  const room = teamApi + '/meetings/' + meeting.id;
  const post = (tab,path,data,status=204) => write(tab,path,'POST',data,status,true);
  const get = async (tab,path) => (await tab.request.get(address+path)).json();
  const help = '/api/support/tickets';
  const ticket = await post(member,help,{teamId:null,meetingId:null,category:'OTHER',title:'일반 문의',body:'테스트'},201);
  assert.equal((await get(member,help)).items[0].id,ticket.id);
  assert.equal((await get(leader,help)).items.length,0);
  assert.notEqual((await leader.request.get(address+'/api/operator/tickets/'+ticket.id)).status(),200);
  console.log('PASS support');
  const board = teamApi+'/board';
  const owner = (await get(member,teamApi)).members.find(m=>m.role==='MEMBER').membershipId;
  const goal = {action:'goal',id:null,title:'발표 준비',owner,notes:'**안건**',state:'DOING',due:''};
  await post(leader,board,goal);
  const first = (await get(member,board)).goals[0];
  await post(member,board,{...goal,id:first.id,version:1,state:'DONE'});
  await post(leader,board,{...goal,id:first.id,version:1},409);
  assert.equal((await get(leader,board)).goals[0].achieved,true);
  const phrase = '응원해요';
  await post(leader,board,{action:'cheer',target:owner,phrase});
  await post(leader,board,{action:'cheer',target:owner,phrase},409);
  const other = await post(member,'/api/teams',{name:'협업 상대'},201);
  const peer = '/api/teams/'+other.id+'/board';
  const send = {action:'send',partner:other.id,phrase};
  await post(leader,board,{action:'request',partner:other.id});
  await post(leader,board,send,403);
  await post(member,peer,{action:'accept',partner:team.id});
  await post(leader,board,send);
  const received = await get(member,peer);
  assert.equal(received.cheers[0].phrase,phrase);
  assert.ok(!received.cheers[0].author && !received.goals.length);
  await post(member,peer,{action:'unlink',partner:team.id});
  await post(leader,board,send,403);
  console.log('PASS goals, conflict, cheers, revocation');
  const shot = async (tab,name) => {
    assert.ok(await tab.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    await tab.screenshot({path:resolve(output,name+'.png')});
  };
  await leader.goto(address+'/teams/'+team.id);
  await leader.getByRole('button',{name:/직책 편집/}).last().click();
  await field(leader,'직책 또는 담당 (선택)').fill('자료 담당');
  await button(leader,'직책 저장').click();
  await leader.locator('.member-row').getByText(/자료 담당/).waitFor();
  await member.goto(address+'/teams/'+team.id);
  await button(member,'멤버').click();
  await member.locator('.member-row').getByText(/자료 담당/).waitFor();
  assert.equal(await member.getByRole('button',{name:/직책 편집/}).count(),0);
  await shot(member,'member-position');
  await button(member,'업무·응원').click();
  await button(member,'업무 추가').click();
  await field(member,'업무 제목').fill('수신자 검증');
  const tasks = region(member, '팀 업무와 응원');
  await button(tasks, '진행 중').click();
  await button(tasks, '오늘').click();
  const due = await field(tasks, '기한 (선택)').inputValue();
  assert.equal(due, (await get(member, board)).today);
  await button(tasks, '내일').click();
  assert.ok(await field(tasks, '기한 (선택)').inputValue() > due);
  await button(tasks, '기한 없음').click();
  assert.equal(await field(tasks, '기한 (선택)').inputValue(), '');
  await button(tasks, '오늘').click();
  await button(member,'업무 저장').click();
  await member.getByText('수신자 검증',{exact:true}).waitFor();
  assert.ok((await get(leader,board)).goals.some(g=>g.title==='수신자 검증' && g.state==='DOING' && g.due===due));
  await tasks.getByRole('checkbox', { name: /내 담당만/ }).check();
  await button(tasks, '진행 중 1').click();
  assert.equal(await tasks.getByRole('article').count(), 1);
  await button(tasks, '수신자 검증 수정').click();
  await member.waitForFunction(() => document.activeElement?.textContent === '업무 수정'
    && document.activeElement.matches('h3'));
  assert.ok(await button(tasks, '오늘').evaluate(node => {
    const b = node.getBoundingClientRect();
    return b.bottom <= document.querySelector('.workspace-nav').getBoundingClientRect().top;
  }));
  await button(tasks, '취소').click();
  await member.waitForFunction(() => document.activeElement?.getAttribute('aria-label') === '수신자 검증 수정');
  await button(tasks, '예정 0').click();
  await button(tasks, '전체 업무 보기').click();
  assert.equal(await tasks.getByRole('article').count(), 2);
  assert.equal(await tasks.getByRole('checkbox', { name: /내 담당만/ }).isChecked(), false);
  await button(leader, '업무·응원 바로가기').click();
  assert.ok(await region(leader,'팀 업무와 응원').evaluate(node => node === document.activeElement));
  console.log('PASS team board deadline shortcuts, status and owner filters, empty recovery and focus');
  await shot(member,'goals');
  await button(member,'이번 주').click();
  await shot(member,'week');
  await button(member,'응원').click();
  await shot(member,'cheers');
  const sent = region(leader, '팀 업무와 응원');
  await button(sent, '응원').click();
  assert.deepEqual(await tasks.getByRole('group', { name: '응원 문구' }).getByRole('button').allTextContents(),
    ['응원해요', '달성을 축하해요']);
  const receivedRow = tasks.locator('.cheer-row');
  assert.equal(await receivedRow.locator('time').getAttribute('datetime'), (await get(member, board)).cheers[0].sentAt);
  assert.equal(await sent.locator('.cheer-row').getByRole('button').count(), 0);
  for (const liked of [true, false]) {
    await receivedRow.getByRole('button', { pressed: !liked }).click();
    await receivedRow.getByRole('button', { pressed: liked }).waitFor();
    const cheer = (await get(member, board)).cheers[0];
    assert.equal(cheer.reacted, liked);
    assert.equal(cheer.reactionCount, Number(liked));
    await button(sent, '새로고침').click();
    await sent.getByRole('img', { name: '하트 ' + Number(liked) + '개', exact: true }).waitFor();
    if (liked) {
      await shot(member, 'cheer-liked-mobile');
      await shot(leader, 'cheer-total-desktop');
    }
  }
  console.log('PASS cheer time, two phrases, mobile reaction toggle and desktop sender count');
  const pair = [leader, member];
  const both = fn => Promise.all(pair.map(fn));
  const input = tab => field(tab,'채팅 메시지');
  const conversation = tab => tab.locator('.chat-feed');
  const visibleRead = () => member.waitForResponse(response =>
    response.url().startsWith(address + '/api/interactions/read-chat/') && response.request().method() === 'POST');
  const assertRead = async (ack, kind) => {
    const response = await ack;
    assert.equal(response.status(), 204);
    const event = response.url().split('/').at(-1);
    const item = (await get(member, '/api/interactions')).items.find(i => i.eventId === event);
    assert.equal(item?.kind, kind);
    assert.equal(item.unread, false);
  };
  await both(tab => tab.getByRole('link',{name:'친구 채팅',exact:true}).click());
  await button(member,'친구 추가').click();
  const issued = member.waitForResponse(r => r.url().endsWith('/api/friends/invitations'));
  await button(member,'초대 링크와 QR 만들기').click();
  const {token: friendToken} = await (await issued).json();
  await member.locator('.friend-add svg').waitFor();
  await button(member,'닫기').click();
  await leader.goto(address+'/friends#invite='+friendToken);
  await button(leader,'요청 보내기').waitFor();
  assert.ok(!leader.url().includes(friendToken));
  await button(leader,'요청 보내기').click();
  await leader.getByText('응답 대기 중').waitFor();
  assert.equal(await leader.locator('.friend-contact').count(),0);
  await member.goto(address+'/inbox');
  await button(member,'친구 요청 확인').click();
  await member.locator('.friend-requests [role=group]:focus').waitFor();
  await shot(member, 'friend-request');
  await button(member,'수락').click();
  await member.locator('.friend-contact').waitFor();
  await leader.goto(address+'/inbox');
  await button(leader,'친구와 대화하기').click();
  await conversation(leader).getByText('첫 메시지를 남겨 보세요.').waitFor();
  console.log('PASS received friend request and accepted friendship open the corresponding request and chat');
  await leader.locator('.friend-manage').click();
  await field(leader,'나만 보는 메모 (선택)').fill('저녁 스터디');
  await button(leader,'메모 저장').click();
  await leader.locator('.friend-contact').getByText('저녁 스터디').waitFor();
  await button(member,'새로고침').click();
  assert.equal(await member.getByText('저녁 스터디').count(),0);
  await both(tab => tab.locator('.friend-contact').click());
  await both(tab => conversation(tab).getByText('첫 메시지를 남겨 보세요.').waitFor());
  await input(leader).fill('친구에게만');
  await input(leader).press('Shift+Enter');
  await input(leader).pressSequentially('hello');
  assert.equal(await input(leader).inputValue(),'친구에게만\nhello');
  const friendRead = visibleRead();
  await input(leader).press('Enter');
  await conversation(member).getByText(/친구에게만/).waitFor();
  await assertRead(friendRead, 'FRIEND');
  await input(member).fill('둘만 보는 답장');
  await button(member,'채팅 보내기').click();
  await conversation(leader).getByText('둘만 보는 답장').waitFor();
  await shot(leader,'friends-desktop');
  await shot(member,'friends-mobile');
  await both(tab => button(tab,'채팅 닫기').click());
  await both(tab => tab.goto(address+teamApi.slice(4)));
  await both(tab => button(tab,'팀 채팅').click());
  await both(tab => conversation(tab).getByText('첫 메시지를 남겨 보세요.').waitFor());
  await input(leader).fill('평소 팀 대화');
  await button(leader,'채팅 접기').click();
  await button(leader,'채팅 펼치기').waitFor();
  await button(leader,'팀 채팅').click();
  assert.equal(await input(leader).inputValue(),'평소 팀 대화');
  // Drop a successful reply after the server writes the message. Retrying must not duplicate it.
  const teamRead = visibleRead();
  let dropped = false;
  await leader.route(address+teamApi+'/chat',async route=>{
    if(route.request().method()!=='POST'||dropped) return route.continue();
    const saved = await route.fetch();
    assert.equal(saved.status(),204);
    dropped = true;
    await route.fulfill({status:502,json:{code:'SERVER_ERROR'}});
  });
  await input(leader).press('Enter');
  await leader.locator('.chat-error').waitFor();
  assert.equal(await input(leader).inputValue(),'평소 팀 대화');
  await input(leader).press('Enter');
  await leader.locator('.chat-error').waitFor({state:'hidden'});
  await leader.waitForFunction(()=>document.querySelector('.chat-editor textarea')?.value==='');
  assert.ok(dropped);
  await leader.unroute(address+teamApi+'/chat');
  await conversation(member).getByText('평소 팀 대화').waitFor();
  await assertRead(teamRead, 'TEAM');
  await input(member).fill('팀에서 답장');
  await button(member,'채팅 보내기').click();
  await conversation(leader).getByText('팀에서 답장').waitFor();
  await shot(leader,'team-desktop');
  await shot(member,'team-mobile');
  await both(tab => button(tab,'채팅 닫기').click());
  console.log('PASS friend approval, keyboard, two-way friend and team chat');
  const detail = address+room.slice(4);
  await Promise.all([leader.goto(detail),member.goto(detail)]);
  await both(tab => button(tab,'통화 채팅').click());
  await both(tab => conversation(tab).getByText('첫 메시지를 남겨 보세요.').waitFor());
  await leader.getByText('실시간 연결됨',{exact:true}).waitFor();
  const meetingRead = visibleRead();
  await leader.getByLabel('채팅 메시지').fill('**실시간 QA**\n\n- [x] 검증\n\n|열|\n|---|\n|값|\n\n<script>bad()</script>');
  await button(leader,'채팅 보내기').click();
  const feed = member.locator('.chat-feed');
  await feed.locator('strong').getByText('실시간 QA',{exact:true}).or(feed.locator('strong').filter({hasText:'실시간 QA'})).first().waitFor();
  assert.equal(await feed.locator('table').count(),1);
  assert.equal(await feed.locator('script').count(),0);
  await assertRead(meetingRead, 'MEETING');
  console.log('PASS visible incoming friend, team and meeting messages clear their own unread notification');
  await shot(member,'chat');
  await button(feed,'원문 보기').click();
  assert.match(await feed.innerText(),/\*\*실시간 QA/);
  await member.getByLabel('채팅 메시지').fill('    답장 확인');
  await button(member,'채팅 보내기').click();
  await leader.locator('.chat-feed').getByText('답장 확인',{exact:true}).first().waitFor();
  assert.equal((await get(leader,room+'/chat')).items[0].body,'    답장 확인');
  const friend = (await get(leader,'/api/friends')).items[0];
  const bodies = async path => (await get(leader,path+'/chat')).items.map(item=>item.body);
  assert.deepEqual(await bodies('/api/friends/'+friend.id),['둘만 보는 답장','친구에게만\nhello']);
  assert.deepEqual(await bodies(teamApi),['팀에서 답장','평소 팀 대화']);
  assert.equal((await bodies(room)).length,2);
  await shot(leader,'call-desktop');
  console.log('PASS disjoint chat histories');
  console.log('PASS bidirectional live Markdown');
  const csrf = (await get(member,'/api/csrf')).token;
  const fixtures = [
    ['md','text/markdown','## 회의록'], ['csv','text/csv','항목,수량\nA,2'],
    ['json','application/json','{"ok":true}'], ['txt','text/plain','한글'],
    ['png','image/png',Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lCf0AAAAASUVORK5CYII=','base64')],
    ['webp','image/webp',Buffer.from('UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA','base64')],
    ['json',null,'invalid'],['png',null,'not png'],['md',null,Buffer.from([0xff])],
  ];
  for (const [ext,type,content] of fixtures) {
    const buffer = Buffer.from(content);
    const response = await member.request.post(address+'/api/files',{
      headers:{'X-CSRF-TOKEN':csrf,'Idempotency-Key':randomUUID()},
      multipart:{scope:'MEETING', meetingId:meeting.id, kind:'ATTACHMENT',
        file:{name:'테스트.'+ext,mimeType:'application/octet-stream',buffer}},
    });
    if (!type) {assert.ok([400,415,422].includes(response.status()),ext+' '+response.status());continue;}
    assert.equal(response.status(),201,ext+' '+await response.text());
    const file = await response.json();
    assert.equal(file.contentType,type);
    const download = await leader.request.get(address+'/api/files/'+file.id+'/content');
    assert.deepEqual(await download.body(),buffer);
  }
  console.log('PASS file round trips');
  const friendship = '/api/friends/'+friend.id;
  async function share(sender, receiver, path, category, name, buffer, caption = '') {
    const media = category !== '파일';
    if (caption) await input(sender).fill(caption);
    await button(sender,'첨부 및 도구').click();
    const picker = sender.waitForEvent('filechooser');
    await button(sender,category).click();
    await (await picker).setFiles({name, mimeType:'application/octet-stream', buffer});
    await button(sender,'첨부 취소').waitFor();
    await shot(sender,'ready-'+name.split('.').at(-1));
    await button(sender,'채팅 보내기').click();
    const receive = button(receiver,name+(media ? ' 열기' : ' 내려받기'));
    await receive.waitFor({timeout:15000});
    await button(sender,'첨부 취소').waitFor({state:'hidden'});
    const messages = (await get(receiver,path+'/chat')).items.filter(m=>m.file?.name===name);
    assert.equal(messages.length,1);
    const [message] = messages;
    assert.equal(message.file.size,buffer.length);
    assert.equal(message.body,caption || name);
    for (const other of [friendship,room,teamApi].filter(other=>other!==path)) {
      assert.equal((await receiver.request.get(address+other+'/chat/files/'+message.id)).status(),404);
      assert.ok(!(await get(receiver,other+'/chat')).items.some(m=>m.file?.name===name));
    }
    const preview = receiver.getByRole('dialog',{name:'첨부 미리보기'});
    if (media) {
      await receive.click();
      await preview.waitFor();
      await receiver.waitForFunction(()=> {
        const element = document.querySelector('.chat-media img, .chat-media audio, .chat-media video');
        return element?.naturalWidth > 0 || element?.readyState >= 2;
      },null,{timeout:7000});
    }
    await shot(receiver,'received-'+name.split('.').at(-1));
    const download = receiver.waitForEvent('download');
    await (media ? button(preview,'원본 내려받기') : receive).click();
    const result = await download;
    assert.equal(result.suggestedFilename(),name);
    assert.deepEqual(await readFile(await result.path()),buffer);
    if (media) await button(preview,'첨부 미리보기 닫기').click();
    console.log('PASS chat file, download, scope',category,name);
    return message.id;
  }
  const wave = Buffer.alloc(844,128);
  Buffer.from('524946464403000057415645666d74201000000001000100401f0000401f0000010008006461746120030000','hex').copy(wave);
  await share(member,leader,room,'오디오','음성.wav',wave,'**녹음**\n확인');
  // Fixed 1-second silent 64x64 color sample, independent of headless capture timing.
  const movie = await readFile(new URL('./chat-sample.mp4',import.meta.url));
  await share(leader,member,room,'동영상','영상.mp4',movie);
  await button(member,'첨부 및 도구').click();
  await button(member,'회차 파일 주고받기').click();
  await button(member,'첨부 새로고침').waitFor();
  await member.getByText('테스트.md',{exact:true}).waitFor();
  await shot(member,'files');
  await button(member,'통화 채팅으로').click();
  await feed.getByText('답장 확인',{exact:true}).first().waitFor();
  await button(member,'채팅 닫기').click();
  await both(tab=>tab.goto(address+teamApi.slice(4)));
  await both(tab=>button(tab,'팀 채팅').click());
  await both(tab=>conversation(tab).getByText('팀에서 답장').waitFor());
  const teamFile = await share(leader,member,teamApi,'사진','발표 사진.png',fixtures[4][2],'팀 공유');
  const wrongTeam = address+'/api/teams/'+other.id+'/chat/files/'+teamFile;
  assert.equal((await member.request.get(wrongTeam)).status(),404);
  const upload = (name,buffer,key=randomUUID()) => member.request.post(address+teamApi+'/chat/files',{
    headers:{'X-CSRF-TOKEN':csrf,'Idempotency-Key':key},
    multipart:{file:{name,mimeType:'application/octet-stream',buffer}},
  });
  const key = randomUUID();
  for (let i=0;i<2;i++) assert.equal((await upload('재시도.txt',Buffer.from('ok'),key)).status(),204);
  assert.equal((await upload('재시도.txt',Buffer.from('changed'),key)).status(),409);
  assert.equal((await upload('크기 초과.txt',Buffer.alloc(10*1024*1024+1,65))).status(),413);
  for (const [name,buffer] of [['표지.png',Buffer.from('text')],['본문.txt',Buffer.alloc(0)],['회의.mp4',Buffer.alloc(64)]]) {
    assert.ok([400,415,422].includes((await upload(name,buffer)).status()));
  }
  assert.equal((await get(leader,teamApi+'/chat')).items.filter(m=>m.file).length,2);
  console.log('PASS retry, conflict, invalid files');
  await exerciseFriendTeamInvite({ leader, member, address, get, write, shot, friend, visibleRead, assertRead });
  await leader.goto(address+'/friends');
  await leader.locator('.friend-contact').click();
  await conversation(leader).getByText('수락한 초대').waitFor();
  // A manually typed copy of the old cheer remains a regular chat message.
  const literal = '🏆 달성을 축하해요';
  await input(leader).fill(literal);
  await button(leader,'채팅 보내기').click();
  await conversation(leader).getByText(literal,{exact:true}).waitFor();
  const history = () => both(async tab => (await get(tab,friendship+'/chat')).items);
  const previous = await history();
  const teamMessages = await bodies(teamApi);
  const sender = (await get(leader,'/api/me')).displayName;
  await input(leader).fill('아직 보내지 않은 메시지');
  const phrases = [['CONGRATS','달성을 축하해요'],['CHEER','응원해요']];
  for (const [code, text] of phrases) {
    await leader.locator('.friend-cheer').click();
    const cheer = leader.locator('.friend-cheer-dialog');
    await button(cheer,text).click();
    const sentCheer = leader.waitForResponse(r => r.url() === address+friendship+'/cheers' && r.request().method()==='POST');
    await button(cheer,'응원 보내기').click();
    const response = await sentCheer;
    assert.equal(response.status(),204);
    assert.ok(response.request().headers()['idempotency-key']);
    assert.deepEqual(response.request().postDataJSON(),{phrase:code});
    await status(leader,'응원을 보냈어요.').waitFor();
  }
  assert.equal(await input(leader).inputValue(),'아직 보내지 않은 메시지');
  assert.deepEqual(await history(),previous,'no new chat messages for either friend');
  assert.deepEqual(await bodies(teamApi),teamMessages);
  const activities = async tab => (await get(tab,'/api/interactions')).items
    .filter(i=>i.kind==='FRIEND' && i.scopeId===friend.id);
  assert.ok(!(await activities(leader)).some(i=>i.cheer));
  const alerts = await activities(member);
  assert.equal(alerts.length,3);
  assert.ok(alerts.every(i=>i.label===sender && i.unread));
  assert.equal(alerts.find(i=>!i.cheer).eventId,previous[1][0].id);
  await member.goto(address+'/inbox');
  const rows = member.locator('.notice-row.friend-cheer-notice');
  for (const [code, text] of phrases) {
    assert.equal(alerts.filter(i=>i.cheer===code).length,1);
    const row = rows.filter({hasText:text});
    await button(row,'응원 읽음 처리').waitFor();
    assert.ok((await row.innerText()).includes(sender));
    assert.equal(await row.getByRole('link').count(),0);
  }
  await shot(member,'friend-cheer-inbox');
  const congrats = rows.filter({hasText:'달성을 축하해요'});
  await button(congrats,'응원 읽음 처리').click();
  await congrats.getByText('읽음',{exact:true}).waitFor();
  assert.equal(member.url(),address+'/inbox');
  assert.equal(await congrats.getByRole('button').count(),0);
  const afterRead = await activities(member);
  assert.equal(afterRead.find(i=>i.cheer==='CONGRATS').unread,false);
  assert.equal(afterRead.find(i=>i.cheer==='CHEER').unread,true);
  assert.equal(afterRead.find(i=>!i.cheer).unread,true);
  await shot(member,'friend-cheer-read');
  const chatRead = visibleRead();
  await button(member,'친구 채팅 열기').click();
  await assertRead(chatRead,'FRIEND');
  await conversation(member).getByText(literal,{exact:true}).waitFor();
  await conversation(member).getByText('수락한 초대').waitFor();
  assert.equal((await activities(member)).find(i=>i.cheer==='CHEER').unread,true);
  assert.deepEqual(await history(),previous);
  assert.equal(await input(leader).inputValue(),'아직 보내지 않은 메시지');
  console.log('PASS separate friend cheer notices, isolated read states, chat draft, typed message and invitation intact');
  const privateId = await share(member,leader,friendship,'파일','친구 메모.md',Buffer.from('친구에게만'));
  await button(leader,'채팅 닫기').click();
  await leader.locator('.friend-manage').click();
  await button(leader,'친구 해제').click();
  await button(leader,'친구 해제').click();
  await leader.getByText('친구 관계를 해제했어요.').waitFor();
  await member.getByText(/이 대화에 더 이상 접근할 수 없어요|친구 목록이 변경됐어요/).waitFor();
  assert.equal(await conversation(member).getByText('둘만 보는 답장').count(),0);
  assert.deepEqual(await activities(member),[],'ended friendship hides notices');
  await both(async tab => assert.ok([403,404].includes((await tab.request.get(address+friendship+'/chat/files/'+privateId)).status())));
  console.log('PASS file return, friend revocation and clearing conversation');
  await leader.close();
  await member.close();
}
