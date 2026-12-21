import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {setTimeout as delay} from 'node:timers/promises';
import {flowing, instrument, stopped} from './meeting-media-browser-smoke.mjs';

const button=(page,name)=>page.getByRole('button',{name,exact:true});
const canvas=page=>page.getByLabel('필기 또는 영역 선택');
const ink=page=>page.locator('.ai-review [data-kind="INK_OR_SKETCH"]');
const panel=page=>page.getByRole('region',{name:'회차 통화',exact:true});
const click=(page,name)=>button(panel(page),name).click();
const viewport={width:1440,height:1000};

async function sketch(page) {
  await ink(page).click();
  await canvas(page).waitFor();
}

async function draw(page, height=.35) {
  await canvas(page).scrollIntoViewIfNeeded();
  const rect=await canvas(page).boundingBox();
  await page.mouse.move(rect.x+rect.width*.18,rect.y+rect.height*height);
  await page.mouse.down();
  await page.mouse.move(rect.x+rect.width*.72,rect.y+rect.height*height,{steps:4});
  await page.mouse.up();
}

async function drawn(page,expected) {
  await canvas(page).waitFor();
  await page.waitForFunction(expected=>{
    const surface=document.querySelector('.ai-review canvas');
    if(!surface) return false;
    const pixels=surface.getContext('2d').getImageData(0,0,900,600).data;
    if(!pixels[3]) return false;
    for(let i=0;i<pixels.length;i+=4) if(pixels[i]<200) return expected;
    return !expected;
  },expected);
}

async function storage({tab,signIn,address,expire}) {
  const today=address+'/today';
  const submit=button(tab.locator('.ai-review'),'초안 요청');
  const key=await tab.evaluate(()=>Object.keys(localStorage).find(k=>k.startsWith('shareroom.ink.')));
  assert.equal(key,undefined);
  await tab.addInitScript(()=>{
    const save=Storage.prototype.setItem;
    Storage.prototype.setItem=function(key,value) {
      if(key.startsWith('shareroom.ink.') && window.storageFault)
        throw new DOMException('synthetic storage failure',window.storageFault);
      return save.call(this,key,value);
    };
  });
  await tab.goto(today);
  await sketch(tab);
  await draw(tab);
  const stored=()=>tab.evaluate(()=>Object.keys(localStorage).filter(k=>k.startsWith('shareroom.ink.'))
    .map(key=>({key,value:JSON.parse(localStorage.getItem(key))})));
  const [saved]=await stored();
  assert.equal(saved.value.sketch.strokes.length,1);
  const jobs=async()=> (await tab.request.get(address+'/api/ai/jobs')).json();
  assert.equal((await jobs()).length,0);
  await tab.reload();
  await sketch(tab);
  await drawn(tab,true);
  assert.equal((await stored())[0].value.expires,saved.value.expires);
  const alert=tab.getByRole('alert').filter({hasText:/이번 변경은 기기에 저장되지 않았어요/});
  for(const fault of ['QuotaExceededError','SecurityError']) {
    await tab.evaluate(name=>{window.storageFault=name;},fault);
    await draw(tab,.65);
    await alert.waitFor();
    assert.deepEqual(await stored(),[saved]);
    assert.equal((await jobs()).length,0);
    if(fault==='QuotaExceededError') {
      await tab.reload();
      await sketch(tab);
      await drawn(tab,true);
      assert.deepEqual(await stored(),[saved]);
    } else {
      await tab.evaluate(()=>{window.storageFault=null;});
      await button(tab,'기기에 다시 저장').click();
      await alert.waitFor({state:'detached'});
      assert.equal((await stored())[0].value.sketch.strokes.length,2);
    }
  }
  console.log('PASS E21 storage quota + permission denial, re-entry, unchanged TTL, retry, server jobs=0');
  for(const raw of ['{',JSON.stringify({...saved.value,expires:Date.now()-1}),
      JSON.stringify({...saved.value,sketch:{...saved.value.sketch,area:{x:.85,y:0,width:.4,height:.4}}})]) {
    await tab.evaluate(({key,raw})=>localStorage.setItem(key,raw),{key:saved.key,raw});
    await tab.reload();
    await sketch(tab);
    await drawn(tab,false);
    assert.deepEqual(await stored(),[]);
  }
  await draw(tab);
  const writes=[];
  await tab.route('**/api/ai/jobs',async route=>{
    const request=route.request();
    if(request.method()!=='POST') return route.continue();
    writes.push(request.headers()['idempotency-key']);
    if(writes.length!==1) return route.continue();
    assert.equal((await route.fetch()).status(),202);
    await route.fulfill({status:502,json:{code:'SERVER_ERROR'}});
  });
  await tab.locator('.ai-review').getByRole('checkbox',{name:/외부 AI 처리/}).check();
  await submit.click();
  await tab.locator('.ai-review [role=alert]').waitFor();
  await submit.click();
  await tab.getByRole('region',{name:'초안 검토'}).waitFor();
  assert.ok(writes[0] && writes.length===2 && writes[0]===writes[1]);
  assert.equal((await jobs()).length,1);
  console.log('PASS E21 malformed + expired + invalid crop hidden, lost-response submits=2 jobs=1');
  await button(tab,'로그아웃').click();
  await tab.getByText('로그아웃했어요.').waitFor();
  assert.equal(await canvas(tab).count(),0);
  await signIn(tab,'repeat-f');
  await tab.getByRole('button',{name:'로그아웃'}).waitFor();
  await tab.goto(today);
  await sketch(tab);
  await drawn(tab,false);
  assert.equal((await jobs()).length,0);
  await draw(tab,.55);
  await tab.waitForLoadState('networkidle');
  await expire('session','repeat-f');
  await tab.reload();
  await tab.getByRole('alert').filter({hasText:'로그인 시간이 만료됐어요'}).waitFor();
  assert.equal(await canvas(tab).count(),0);
  await signIn(tab,'repeat-e');
  await button(tab,'로그아웃').waitFor();
  await tab.goto(today);
  await sketch(tab);
  await drawn(tab,true);
  assert.equal((await jobs()).length,1);
  await button(tab,'기기 필기 원본 지우기').click();
  await drawn(tab,false);
  assert.equal((await stored()).length,1);
  assert.equal((await jobs()).length,1);
  console.log('PASS E21 logout, other account, expired session, same account recovery, local erase server jobs=1');
  await deletedDraft({tab,signIn,address,stored,jobs});
}

async function deleteFixture(profile,address,account,unchanged) {
  assert.equal(new URL(address).hostname,'127.0.0.1');
  await profile.goto(address+'/profile');
  assert.equal((await (await profile.request.get(address+'/api/me')).json()).displayName,'반복 모임 검증 '+account);
  const settings=profile.getByRole('region',{name:'내 데이터',exact:true});
  const path=address+'/api/me/data-requests';
  const requested=profile.waitForResponse(r=>r.url()===path && r.request().method()==='POST');
  await button(settings,'계정 삭제 요청').click();
  const pending=await (await requested).json();
  assert.equal(pending.status,'PENDING');
  const url=path+'/'+pending.id+'/confirm';
  await button(settings,'삭제 확인').click();
  const dialog=profile.getByRole('dialog',{name:'계정을 삭제할까요?'});
  await dialog.getByText(/이 브라우저에 저장한 내 필기.*저장소 접근이 차단.*다른 기기/).waitFor();
  const submit=button(dialog,'계정 영구 삭제');
  if(unchanged) {
    await unchanged();
    // Failures are injected only for the confirmation URL. The final completion uses PostgreSQL.
    await profile.route(url,route=>route.fulfill({status:403,json:{code:'FORBIDDEN'}}),{times:1});
    await submit.click();
    await dialog.getByRole('alert').waitFor();
    await unchanged();
    await profile.route(url,route=>route.fulfill({json:{...pending,status:'BLOCKED'}}),{times:1});
    await submit.click();
    await settings.getByText('계정 삭제 · 팀장 위임 필요',{exact:true}).waitFor();
    await unchanged();
    await profile.reload();
    await button(settings,'삭제 확인').click();
  } else {
    await profile.evaluate(()=>{
      Object.defineProperty(window,'localStorage',{configurable:true,get(){
        throw new DOMException('Synthetic storage denial','SecurityError');
      }});
    });
  }
  const confirmed=profile.waitForResponse(r=>r.url()===url && r.request().method()==='POST');
  await submit.click();
  const response=await confirmed;
  assert.equal(response.status(),200);
  assert.equal((await response.json()).status,'COMPLETED');
  await profile.getByRole('status').filter({hasText:'계정을 삭제했어요.'}).waitFor();
}

async function deletedDraft({tab,signIn,address,stored,jobs}) {
  const me=async()=>tab.request.get(address+'/api/me');
  const owner=await (await me()).json();
  assert.equal(owner.displayName,'반복 모임 검증 E');
  const [oldJob]=await jobs();
  const status=address+'/api/ai/jobs/'+oldJob.id+'/status';
  assert.equal((await tab.request.get(status)).status(),200);
  // E has a stroke at the top and bottom. F already has one in the middle.
  const bands=()=>canvas(tab).evaluate(surface=>{
    const pixels=surface.getContext('2d').getImageData(0,0,900,600).data;
    const found=[false,false,false];
    for(let i=0;i<pixels.length;i+=4) {
      if(pixels[i+3] && pixels[i]<200) found[Math.floor(i/(4*900*200))]=true;
    }
    return found;
  });
  await draw(tab,.25);
  await draw(tab,.75);
  assert.deepEqual(await bands(),[true,false,true]);
  const prefix='shareroom.ink.'+owner.id+'.';
  const before=await stored();
  const mine=before.find(item=>item.key===prefix+'.');
  const others=before.filter(item=>!item.key.startsWith(prefix));
  assert.equal(others.length,1);
  await tab.evaluate(({key,value})=>localStorage.setItem(key,JSON.stringify(value)),
    {key:prefix+'member.meeting',value:mine.value});
  const original=await stored();
  assert.equal(original.length,3);
  const profile=await tab.context().newPage();
  profile.setDefaultTimeout(12000);
  await deleteFixture(profile,address,'E',async()=>assert.deepEqual(await stored(),original));
  await canvas(tab).waitFor({state:'detached'});
  await tab.getByRole('link',{name:'Google로 로그인'}).waitFor();
  assert.equal((await me()).status(),401);
  assert.equal((await tab.request.get(status)).status(),401);
  assert.deepEqual(await stored(),others);
  await profile.close();
  await signIn(tab,'repeat-e');
  await tab.getByText('Google 로그인을 완료하지 못했어요. 다시 시도해 주세요.').waitFor();
  assert.equal((await me()).status(),401);
  assert.equal(await canvas(tab).count(),0);
  for(const account of ['repeat-f','repeat-d']) {
    await signIn(tab,account);
    await button(tab,'로그아웃').waitFor();
    assert.notEqual((await (await me()).json()).id,owner.id);
    await tab.goto(address+'/today');
    await sketch(tab);
    await drawn(tab,account==='repeat-f');
    assert.deepEqual(await bands(),[false,account==='repeat-f',false]);
    assert.equal((await jobs()).length,0);
    assert.equal((await tab.request.get(status)).status(),404);
    if(account==='repeat-f') {
      await button(tab,'로그아웃').click();
      await tab.getByText('로그아웃했어요.').waitFor();
      assert.deepEqual(await stored(),others);
    }
  }
  console.log('PASS E21 PENDING/403/BLOCKED unchanged, deletion=COMPLETED sibling_canvas=detached relogin=401'+
    ' other_job=404 own_or_empty=2 old_ink_keys=2->0 other_keys=1->1');
  await draw(tab,.3);
  const denied=await stored();
  assert.equal(denied.length,2);
  await deleteFixture(tab,address,'D');
  assert.equal((await me()).status(),401);
  await tab.reload();
  await tab.getByRole('link',{name:'Google로 로그인'}).waitFor();
  assert.deepEqual(await stored(),denied);
  assert.equal(await canvas(tab).count(),0);
  console.log('PASS E21 injected SecurityError deletion=COMPLETED session=401 denied_ink_keys=1 other_keys=1');
}

export async function exerciseDevices({page,signIn,address,oidc,expire}) {
  const login=async account=>{
    const tab=await page(viewport);
    await tab.context().route(url=>url.origin!==address && url.origin!==oidc.origin,route=>route.abort());
    await tab.goto(address+'/teams');
    await signIn(tab,account);
    await tab.getByRole('heading',{name:'내 팀',exact:true}).waitFor();
    return tab;
  };
  const [owner,first,independent,drafts]=await Promise.all([
    login('repeat-a'),login('repeat-b'),login('repeat-b'),login('repeat-e')]);
  const second=await first.context().newPage();
  second.setDefaultTimeout(12000);
  const errors=[];
  second.on('pageerror',error=>errors.push(error.message));
  const get=async(tab,path)=>(await tab.request.get(address+path)).json();
  const api=async(tab,path,method,data,expected,key)=>{
    const headers={'X-CSRF-TOKEN':(await get(tab,'/api/csrf')).token};
    if(key) headers['Idempotency-Key']=key;
    const result=await tab.request.fetch(address+path,{method,headers,data});
    if(expected===undefined) return result.status();
    assert.equal(result.status(),expected,method+' '+path.replace(/[0-9a-f-]{36}/g,'{id}'));
    return expected===204||expected>=400 ? null : result.json();
  };
  const team=await api(owner,'/api/teams','POST',{name:'다중 탭 합성 팀'},201,randomUUID());
  const path='/api/teams/'+team.id;
  const {inviteUrl}=await api(owner,path+'/invitations','POST',undefined,201);
  const token=new URLSearchParams(new URL(inviteUrl).hash.slice(1)).get('token');
  await api(first,'/api/invitations/accept','POST',{token},200);
  const member=(await get(first,path)).members.find(m=>m.role==='MEMBER');
  const {id}=await api(owner,path+'/meetings','POST',{
    title:'임대와 저장소',startsAt:null,callUrl:null,preparations:[]},201);
  const room=path+'/meetings/'+id;
  const url=address+room.slice(4)+'#live-stage';
  const media=room+'/media-session';
  const joinApi=async tab=>api(tab,media,'POST',undefined,200,randomUUID());
  const sync=(tab,id,status=200)=>api(tab,media+'/'+id+'/sync','POST',undefined,status);
  const publish=(tab,id,enabled)=>api(tab,media+'/'+id+'/sources/SCREEN','PUT',{enabled});
  const late=(tab,from,to)=>api(tab,media+'/'+from+'/signals/'+to,'PUT',
    {type:from<to?'offer':'answer',sdp:'synthetic delayed signal'},404);
  const leave=(tab,id)=>api(tab,media+'/'+id,'DELETE',undefined,204);

  async function leases() {
    const before=await joinApi(first),start=Date.now();
    const after=await joinApi(independent),other=Date.now();
    assert.deepEqual(after.ice.iceServers,[]);
    assert.equal(after.peers.length,2);
    assert.notEqual(before.selfId,after.selfId);
    const race=await Promise.all([publish(first,before.selfId,true),publish(independent,after.selfId,true)]);
    assert.deepEqual(race.sort(),[204,409]);
    await delay(Math.max(0,start+19000-Date.now()));
    const remaining=await sync(first,before.selfId);
    const beforeMs=Date.now()-start;
    assert.equal(remaining.peers.filter(p=>p.screen).length,1);
    await delay(Math.max(0,other+20400-Date.now()));
    await sync(independent,after.selfId,404);
    const afterMs=Date.now()-other;
    assert.ok(beforeMs<20000 && afterMs>20000);
    assert.equal(await publish(first,before.selfId,true),204);
    const resumed=await joinApi(independent);
    assert.notEqual(resumed.selfId,after.selfId);
    await late(independent,after.selfId,before.selfId);
    assert.equal((await sync(first,before.selfId)).signals.length,0);
    await leave(first,before.selfId);
    await leave(independent,resumed.selfId);
    console.log('PASS E16 profiles=2 simultaneous_screen=204,409 prior_sync_ms='+beforeMs+
      ' expired_sync_ms='+afterMs+' late=404');
  }
  await Promise.all([leases(),storage({tab:drafts,signIn,address,expire})]);
  await drafts.close();

  async function join(tab) {
    const accepted=tab.waitForResponse(r=>new URL(r.url()).pathname===media && r.request().method()==='POST');
    await click(tab,'통화 입장');
    const response=await accepted;
    assert.equal(response.status(),200);
    await button(panel(tab),'통화 나가기').waitFor();
    return response.json();
  }
  for(const tab of [first,second,owner]) {
    if(tab===first) await first.clock.install();
    await instrument(tab,address);
    await tab.goto(url);
    await button(panel(tab),'통화 입장').waitFor();
  }
  await sketch(second);
  await draw(second);
  await drawn(second,true);
  // A browser may exempt active capture from background freezing. Stop page
  // timers explicitly and verify that the actual database lease expires.
  const sleeping=await join(first);
  await click(first,'카메라 켜기');
  await button(panel(first),'카메라 끄기').waitFor();
  await first.clock.pauseAt(new Date(await first.evaluate(()=>Date.now()+1000)));
  // Advancing to the pause instant can fire the last scheduled heartbeat.
  // Start the observation after that request and an explicit baseline sync.
  await delay(500);
  await first.waitForLoadState('networkidle');
  await sync(second,sleeping.selfId);
  let renewals=0;
  const count=request=>{if(request.url().includes('/'+sleeping.selfId+'/sync')) renewals++;};
  first.on('request',count);
  try {
    await delay(21000);
    assert.equal(renewals,0);
    await sync(second,sleeping.selfId,404);
  } finally {
    first.off('request',count);
    await first.clock.resume();
  }
  const resumedAt=Date.now();
  await stopped(first);
  console.log('PASS E16 paused_page_timers_ms=21000 renewals=0 lease=404 resume_stopped_ms='+(Date.now()-resumedAt));
  const previous=await join(first);
  assert.notEqual(previous.selfId,sleeping.selfId);
  assert.equal(previous.peers[0].camera,false);
  await click(first,'마이크 켜기');
  await button(panel(first),'마이크 끄기').waitFor();
  const replacement=await join(second);
  const started=Date.now();
  await stopped(first);
  const replaceMs=Date.now()-started;
  assert.notEqual(previous.selfId,replacement.selfId);
  assert.equal(replacement.peers.length,1);
  await sync(first,previous.selfId,404);
  await late(first,previous.selfId,replacement.selfId);
  await click(second,'카메라 켜기');
  await button(panel(second),'카메라 끄기').waitFor();
  await second.context().setOffline(true);
  await stopped(second);
  await second.context().setOffline(false);
  const again=await join(second);
  assert.notEqual(again.selfId,replacement.selfId);
  assert.equal(again.peers.length,1);
  assert.equal(again.peers[0].camera,false);
  console.log('PASS E16 same_session=1 old_signal=404 replacement_ms='+replaceMs+' offline_reentry_camera=false');
  const observer=await join(owner);
  await sketch(first);
  await drawn(first,true);
  for(const source of ['마이크 켜기','카메라 켜기','화면 공유 시작']) await click(second,source);
  await panel(owner).getByText(/님이 화면을 공유하고 있어요/).waitFor();
  await panel(owner).getByRole('link',{name:'공유 화면 보기'}).waitFor({timeout:25000});
  await flowing(owner,'screen');
  assert.equal(await second.evaluate(()=>window.testMedia.tracks.filter(track=>track.readyState==='live').length),3);
  assert.ok(await button(panel(owner),'화면 공유 시작').isDisabled());
  const revoked=Date.now();
  await api(owner,path+'/members/'+member.membershipId,'DELETE',undefined,204);
  await stopped(second);
  const stoppedMs=Date.now()-revoked;
  await panel(owner).getByText(/참가자 1명/).waitFor();
  const removedMs=Date.now()-revoked;
  assert.equal((await sync(owner,observer.selfId)).peers.length,1);
  await late(second,again.selfId,observer.selfId);
  await canvas(first).waitFor({state:'detached'});
  await canvas(second).waitFor({state:'detached'});
  await second.reload();
  await second.getByRole('heading',{name:'회차를 열 수 없어요'}).waitFor();
  assert.equal(await ink(second).count(),0);
  assert.equal(await canvas(second).count(),0);
  await click(owner,'카메라 켜기');
  await button(panel(owner),'카메라 끄기').waitFor();
  await owner.evaluate(()=>document.dispatchEvent(new Event('freeze')));
  await stopped(owner);
  await button(panel(owner),'통화 입장').waitFor();
  console.log('PASS E16 synthetic freeze event stopped capture and left the room');
  assert.deepEqual(errors,[]);
  console.log('PASS E16 E21 revoke_tracks_ms='+stoppedMs+' observer_removed_ms='+removedMs+
    ' revoked_signal=404 revoked_visible_sketches=0');

  const jobs='/api/ai/jobs';
  const memo=text=>({kind:'PERSONAL_PLAN',externalConsent:true,text});
  for(const text of [' ','가'.repeat(11999)+'😀!'])
    await api(owner,jobs,'POST',memo(text),400,randomUUID());
  for(const text of ['가','가'.repeat(11999),'가'.repeat(11999)+'😀','가\n'+'가'.repeat(11997)]) {
    const job=await api(owner,jobs,'POST',memo(text),202,randomUUID());
    assert.equal(job.input.text,text);
    const status=address+jobs+'/'+job.id+'/status';
    const probe=await owner.request.get(status);
    assert.equal(probe.status(),200);
    assert.match(probe.headers()['cache-control'],/no-store/);
    assert.deepEqual(Object.keys(await probe.json()).sort(),['inputDeleted','status']);
    assert.equal((await second.request.get(status)).status(),404);
  }
  console.log('PASS B25 B36 HTTP accepted=4 rejected=2 statuses_private=4 other_account=404');
}
