// node scripts/cheer-reactions-smoke.mjs <playwright-core/index.mjs> <output directory> [--webkit]
import { pathToFileURL } from 'node:url';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import assert from 'node:assert/strict';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
mkdirSync(out, {recursive:true});
const dist = resolve('frontend/dist');
const apple = process.argv.includes('--webkit');
const origin='https://qa.invalid';
const uid = i => '00000000-0000-4000-8000-'+String(i).padStart(12,'0');
const team={id:uid(1), role:'MEMBER', name:'매주 한 권 독서 모임'};
const members=['지우','민지','다온','하늘'].map((displayName,i) => ({
  membershipId:uid(i+2),accountId:i===0?'qa':uid(50+i),displayName,role:i===1?'LEADER':'MEMBER'
}));
const teamPath='/teams/'+team.id, meeting={id:uid(6),teamId:team.id,title:'이번 달 책 한 권 정리와 다음 모임 준비',status:'SCHEDULED',version:1,startsAt:'2026-12-20T10:30:00Z',callUrl:null};
const prep = ['발표 순서 확정','발제문 공유','작가 인터뷰 요약','마지막 장 토론 질문','다음 책 후보 정리'].map((title,i)=>({id:uid(20+i),title,dueAt:meeting.startsAt}));
const day='2026-12-19';
const base=[[1,2,'응원해요'],[3,1,'달성을 축하해요'],[2,3,'고마워요'],[1,0,'달성을 축하해요'],[0,1,'응원해요'],[3,1,'달성을 축하해요'],[1,3,'고마워요']].map(([a,b,phrase],i)=>({id:uid(10+i),author:members[a].membershipId,target:members[b].membershipId,phrase,day,partner:null,sentAt:day+'T0'+(7-i)+':08:00Z'}));
const me = members[0].membershipId;
const browser = apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
const results = [], errors = [];
try {
  for (const width of apple ? [390] : [360,1366,320,768]) {
    const mobile=width<640, height=mobile?800:900;
    const page=await browser.newPage({hasTouch:mobile,isMobile:mobile,locale:'ko-KR',timezoneId:'America/Los_Angeles',viewport:{width,height},serviceWorkers:'block',
      userAgent:apple ? 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1' : mobile?'Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/145.0.0.0 Mobile Safari/537.36':undefined});
    await page.clock.setFixedTime(new Date(day+'T07:52:00Z'));
    await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
    page.setDefaultTimeout(5500);
    page.on('pageerror',e=>errors.push(e.message));
    let received = base.map((c,i) => ({...c, canReact:c.author!==me, reacted:false, reactionCount:i%3}));
    const linked = received[3];
    const older = {...linked, id:uid(29), day:'2026-12-12', sentAt:'2026-12-11T15:08:00Z'};
    let read=false, fail=true, failedKey, conflict=false, leader=false, stale=false;
    const goals = ['발제문 작성', '읽은 책 정리'].map((title,i)=>({id:uid(200+i),title,owner:members[i].membershipId,
      due:null,notes:'',state:'DONE',version:1,achieved:true}));
    let sentCheers=[];
    const partner={name:'다정한 모임', id:uid(88), accepted:true};
    const writes=[];
    await page.route('**/*',route=>{
      const req=route.request(),url=new URL(req.url()),p=url.pathname;
      const json=(body,status=200)=>route.fulfill({json:body,status});
      if(url.origin!==origin)return route.abort();
      if(req.isNavigationRequest()||p.startsWith('/assets/')||p.startsWith('/icons/'))return route.fulfill({path:resolve(dist,req.isNavigationRequest()?'index.html':p.slice(1))});
      if(p==='/api/me')return json({id:'qa',displayName:'지우',today:day,timeZone:'Asia/Seoul'});
      if(p==='/api/notices')return json({items:[],unreadCount:0,nextCursor:null});
      if(p==='/api/interactions')return json({viewer:'qa',items:[{id:uid(40),eventId:base[3].id,kind:'CHEER',scopeId:team.id,teamId:team.id,label:team.name,happenedAt:linked.sentAt,unread:!read}]});
      if(p.startsWith('/api/interactions/') && p.includes('/read/')){read=true;return route.fulfill({status:204});}
      if(p==='/api/csrf')return json({headerName:'X-CSRF-TOKEN',token:'qa'});
      if(p==='/api'+teamPath)return json({team:leader?{...team,role:'LEADER'}:team,
        members:leader?members.map((m,i)=>({...m,role:i===0?'LEADER':'MEMBER'})):members,activeInvitationId:null});
      if(p.endsWith('/notice-preferences/me'))return json({policy:{scope:'ALL'},preferences:{}});
      if(p==='/api'+teamPath+'/meetings')return json({current:meeting,recent:[]});
      if(p==='/api'+teamPath+'/meetings/'+meeting.id)return json({meeting,materials:[],preparations:prep,reminderEnabled:false});
      if(p.endsWith('/board') && req.method()==='POST'){
        const data=req.postDataJSON(), key=req.headers()['idempotency-key'];
        assert.ok(key);
        writes.push(data);
        if(data.action==='react'){
          if(fail){fail=false;failedKey=key;return json({},503);}
          if(failedKey){assert.equal(key,failedKey);failedKey=null;}
          const c=[...received,older].find(c=>c.id===data.cheerId);
          assert.ok(c.canReact);
          c.reactionCount+=Number(data.reacted)-Number(c.reacted);
          c.reacted=data.reacted;
        } else {
          if(conflict){conflict=false;return json({code:'VERSION_CONFLICT'},409);}
          const added={id:uid(80+writes.length),phrase:data.phrase,day,sentAt:day+'T07:52:00Z',
            canReact:false,reacted:false,reactionCount:0};
          if(data.action==='send')sentCheers.unshift({...added,author:null,target:null,partner:partner.name});
          else received.unshift({...added,author:me,target:data.target,partner:null});
        }
        return route.fulfill({status:204});
      }
      if(p.endsWith('/board')){
        if(stale){stale=false;return json({},503);}
        const linkedCheer=[...received,older].find(c=>c.id===url.searchParams.get('cheerId'))??null;
        return json({goals,links:leader?[partner]:[],cheers:received,sentCheers,linkedCheer,today:day});
      }
      if(p.includes('entitlement'))return json({searchEnabled:false,auditHistoryEnabled:false});
      if (/materials|shared-tasks|availability|live-stages|templates/.test(p)) return json({items:[],viewer:'qa',nextCursor:null});
      return json({},503);
    });
    const board=page.locator('.board');
    const button=name=>page.getByRole('button',{name,exact:true});
    const input=board.getByRole('combobox',{name:/받는 사람 또는 팀/});
    const link=board.locator('[data-linked-cheer]');
    const shot=async name=>{
      await page.mouse.move(0,0);
      await page.waitForTimeout(180);
      await page.screenshot({path:resolve(out,name+'-'+width+'.png'),animations:'disabled'});
      const stats=await page.evaluate(()=>{
        const item=document.querySelector('[data-linked-cheer]');
        return {overflow:document.documentElement.scrollWidth-innerWidth,
          top:item?.getBoundingClientRect().top,bottom:item?.getBoundingClientRect().bottom,
          focus:!!item && item===document.activeElement,
          safeBottom:innerWidth<=640?document.querySelector('.workspace-nav').getBoundingClientRect().top:innerHeight};
      });
      results.push({width,name,...stats});
      assert.equal(stats.overflow,0,name);
      if(['landing','previous','missing'].includes(name)){
        assert.ok(stats.top>=55 && stats.bottom<stats.safeBottom,JSON.stringify(stats));
        assert.ok(stats.focus,'알림 응원 초점');
      }
    };
    await page.goto(origin+'/inbox');
    await button('응원 열기').click();
    await link.waitFor();
    await shot('landing');
    assert.ok(read && page.url().endsWith('#cheers-'+linked.id));
    assert.equal(await link.count(),1);
    assert.equal(await link.locator('time').innerText(),'오늘 13:08');
    assert.deepEqual(await board.locator('.cheer-choices button').allTextContents(),['응원해요','달성을 축하해요']);
    assert.ok(await board.getByText('고마워요',{exact:true}).count());
    const heart=link.getByRole('button');
    assert.equal(await heart.getAttribute('aria-pressed'),'false');
    assert.ok((await heart.boundingBox()).height>=44);
    await heart.press('Enter');
    await link.getByRole('alert').waitFor();
    assert.equal(await heart.getAttribute('aria-pressed'),'false');
    await heart.press('Enter');
    await link.locator('[aria-pressed=true]').waitFor();
    assert.equal(await heart.innerText(),'1');
    await link.locator('button:focus').waitFor();
    await shot('heart');
    await page.reload();
    await link.locator('[aria-pressed=true]').waitFor();
    await heart.click();
    await link.locator('[aria-pressed=false]').waitFor();
    assert.equal(await heart.innerText(),'0');
    assert.deepEqual(writes.map(w=>w.reacted),[true,true,false]);
    await button('받은 응원 1').click();
    assert.equal(await board.locator('article').count(),1);
    await button('보낸 응원 1').click();
    assert.equal(await board.locator('article button').count(),0);
    await button('전체 7').click();
    await button('이번 주').click();
    const quick=board.getByRole('button',{name:/축하하기/});
    assert.equal(await quick.count(),1);
    await shot('week');
    await quick.click();
    await board.locator('.cheer-compose:focus').waitFor();
    assert.equal(await input.inputValue(),members[1].membershipId);
    assert.equal(await button('달성을 축하해요').getAttribute('aria-pressed'),'true');
    assert.equal(writes.length,3,'축하하기는 미리 선택만 한다');
    await input.selectOption(members[1].membershipId);
    await button('달성을 축하해요').click();
    await board.evaluate(el=>el.scrollIntoView({block:'start'}));
    await shot('board');
    await button('응원 보내기').press('Enter');
    await button('보낸 응원 2').waitFor();
    await board.getByText('민지 님에게 응원을 보냈어요.').waitFor();
    await board.locator('.cheer-compose [role=status]:focus').waitFor();
    assert.deepEqual(writes.at(-1),{action:'cheer',target:members[1].membershipId,phrase:'달성을 축하해요'});
    await shot('sent');
    await input.selectOption(members[2].membershipId);
    assert.equal(await board.getByRole('status').count(),0);
    conflict=true;
    await button('응원 보내기').click();
    await board.getByText(/방금 응원을 보냈어요/).waitFor();
    stale=true;
    await heart.click();
    await board.getByText(/응원 목록을 업데이트하지 못했어요/).waitFor();
    await board.locator('.team-actions button:focus').waitFor();
    assert.ok(await heart.isDisabled());
    await board.getByRole('button',{name:'새로고침'}).click();
    await link.locator('[aria-pressed=true]').waitFor();
    assert.equal(await heart.innerText(),'1');
    received=[];
    await page.goto(origin+teamPath+'#cheers-'+older.id);
    await page.reload();
    await link.waitFor();
    await shot('previous');
    await button('전체 0').waitFor();
    assert.equal(await link.locator('time').innerText(),'12월 12일 00:08');
    await heart.click();
    await link.locator('[aria-pressed=true]').waitFor();
    await page.goto(origin+teamPath+'#cheers-'+uid(98));
    await page.reload();
    await board.getByText(/알림의 응원을 찾을 수 없어요/).waitFor();
    await shot('missing');
    leader=true;
    received=[{...linked,partner:partner.name,author:null,target:null}];
    await page.goto(origin+teamPath+'#cheers');
    await page.reload();
    await input.selectOption('team/'+partner.id);
    await button('응원 보내기').click();
    await button('보낸 응원 1').click();
    await board.getByText('나 → '+partner.name,{exact:true}).waitFor();
    assert.equal(await board.locator('article button').count(),0);
    assert.deepEqual(writes.at(-1),{action:'send',partner:partner.id,phrase:'응원해요'});
    await button('받은 응원 1').click();
    await board.getByText(partner.name+' → 우리 팀',{exact:true}).waitFor();
    assert.equal(await board.locator('article button').count(),1);
    await shot('partner');
    await page.close();
    console.log('PASS',width,'KST, alert focus, retries, heart toggle, keyboard, filters, quick congrats, send, cooldown error, archive, partner privacy');
  }
  assert.deepEqual(errors,[]);
} finally {
  writeFileSync(resolve(out,'results.json'),JSON.stringify({results,errors},null,2));
  await browser.close();
}
