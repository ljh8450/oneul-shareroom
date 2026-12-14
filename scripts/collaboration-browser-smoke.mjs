import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

const button = (scope, name) => scope.getByRole('button', { name, exact: true });
const field = (scope, name) => scope.getByLabel(name, { exact: true });
const region = (scope, name) => scope.getByRole('region', { name, exact: true });
const status = (scope, text) => scope.getByRole('status').filter({ hasText: text });

export async function exerciseCollaboration({ page, signIn, address, output }) {
  const [leader, member] = await Promise.all(['repeat-a', 'repeat-c'].map(async (account, index) => {
    const tab = await page(index ? { width: 390, height: 844 } : { width: 1440, height: 900 });
    await tab.goto(address);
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
  await member.goto(address+'/teams/'+team.id);
  await button(member,'업무·응원').click();
  await button(member,'업무 추가').click();
  await field(member,'업무 제목').fill('수신자 검증');
  await button(member,'업무 저장').click();
  await member.getByText('수신자 검증',{exact:true}).waitFor();
  assert.ok((await get(leader,board)).goals.some(g=>g.title==='수신자 검증'));
  await shot(member,'goals');
  await button(member,'이번 주').click();
  await shot(member,'week');
  await button(member,'응원').click();
  await shot(member,'cheers');
  const detail = address+room.slice(4);
  await Promise.all([leader.goto(detail),member.goto(detail)]);
  await member.getByLabel('회차 보기 더보기').selectOption({label:'채팅'});
  await leader.getByText('실시간 연결됨',{exact:true}).waitFor();
  await leader.getByLabel('채팅 메시지').fill('**실시간 QA**\n\n- [x] 검증\n\n|열|\n|---|\n|값|\n\n<script>bad()</script>');
  await button(leader,'채팅 보내기').click();
  const feed = member.locator('.chat-feed');
  await feed.locator('strong').getByText('실시간 QA',{exact:true}).or(feed.locator('strong').filter({hasText:'실시간 QA'})).first().waitFor();
  assert.equal(await feed.locator('table').count(),1);
  assert.equal(await feed.locator('script').count(),0);
  await shot(member,'chat');
  await button(feed,'원문 보기').click();
  assert.match(await feed.innerText(),/\*\*실시간 QA/);
  await member.getByLabel('채팅 메시지').fill('    답장 확인');
  await button(member,'채팅 보내기').click();
  await leader.locator('.chat-feed').getByText('답장 확인',{exact:true}).first().waitFor();
  assert.equal((await get(leader,room+'/chat')).items[0].body,'    답장 확인');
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
  await button(member,'회차 파일 주고받기').click();
  await button(member,'첨부 새로고침').waitFor();
  await member.getByText('테스트.md',{exact:true}).waitFor();
  await shot(member,'files');
  await leader.close();
  await member.close();
}
