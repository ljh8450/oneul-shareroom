// node scripts/reuse-preparations-smoke.mjs <playwright-core/index.mjs> <output> [dist] [--webkit]
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const out = resolve(process.argv[3]);
const dist = resolve(process.argv[4] && !process.argv[4].startsWith('--') ? process.argv[4] : 'frontend/dist');
const apple = process.argv.includes('--webkit');
mkdirSync(out, {recursive:true});
const origin = 'https://qa.invalid';
const id = n => '11111111-1111-4111-8111-' + String(n).padStart(12, '0');
const team = { id: id(1), name: '토요 독서 모임', role: 'LEADER' };
const members = ['지우', '민서', '준호'].map((displayName, i) => ({
  displayName, membershipId: id(2+i), accountId: id(5+i), role: i ? 'MEMBER' : 'LEADER',
}));
const source = {id:id(8), teamId:team.id, title:'토요 독서 모임 · 8회차', status:'SCHEDULED',
  startsAt:'2026-12-26T01:00:00Z', version:1};
const titles = ['인상 깊은 문장 고르기', '토론 질문 두 개 준비하기', '연말 추천 도서 정리하기'];
const items = titles.map((title, i) => ({
  title, id:id(10+i), assigneeMembershipId:members[1].membershipId, dueKind:'FIXED',
  fixedDueAt:source.startsAt, dueAt:source.startsAt, version:1, memo:'개인 메모 표식', completedAt:source.startsAt,
}));
const teamPath = '/teams/'+team.id, path = teamPath+'/meetings/'+source.id, nextPath = teamPath+'/meetings/'+id(9);
const browser = apple ? await webkit.launch() : await chromium.launch({channel:'chrome'});
try {
  for (const width of apple ? [390] : [390,320,1280]) {
    const mobile = width <= 640;
    const page = await browser.newPage({viewport:{width,height:844}, deviceScaleFactor:width === 390 ? 2 : 1,
      serviceWorkers:'block', isMobile:mobile, hasTouch:mobile, locale:'ko-KR', timezoneId:'Asia/Seoul'});
    page.setDefaultTimeout(7000);
    await page.clock.setFixedTime(new Date('2026-12-26T11:20:00+09:00'));
    const errors = [], writes = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
    let current = source, next = null, viewer = members[0], preparations = [...items, {...items[0],id:id(14)}];
    await page.route('**/*', route => {
      const req = route.request(), url = new URL(req.url()), p = url.pathname;
      if (url.origin !== origin) return route.abort();
      if (req.isNavigationRequest() || /^\/(assets|icons)\//.test(p)) {
        const file = resolve(dist,req.isNavigationRequest() ? 'index.html' : p.slice(1));
        assert.ok(file.startsWith(dist+sep));
        return route.fulfill({path:file});
      }
      if (p === '/api'+path+'/finalize' && req.method() === 'POST') {
        const body = req.postDataJSON();
        writes.push({body,key:req.headers()['idempotency-key']});
        next = {...body.nextMeeting,id:id(9),teamId:team.id,status:'UNSCHEDULED',previousMeetingId:source.id,version:1};
        current = {...source,status:'COMPLETED',nextMeetingId:next.id,summary:body.summary,version:2};
        if (writes.length === 1) return route.abort();
        return route.fulfill({json:{meeting:current,nextMeeting:next}});
      }
      const data = {
        '/api/me':{id:viewer.accountId,displayName:viewer.displayName,today:'2026-12-26',timeZone:'Asia/Seoul'},
        '/api/teams':{items:[{...team,role:viewer.role}]},
        '/api/csrf':{token:'test',headerName:'X-CSRF-TOKEN'},
        '/api/inbox/unread-count':{viewer:viewer.accountId,notices:0,interactions:0},
        ['/api'+teamPath]:{team:{...team,role:viewer.role},members,activeInvitationId:null},
        ['/api'+teamPath+'/materials']:{items:[]},
        ['/api'+path]:{meeting:current,materials:[],preparations,reminderEnabled:false},
        ['/api'+nextPath]:{meeting:next,materials:[],preparations:next?.preparations ?? [],reminderEnabled:false},
        ['/api'+path+'/shared-tasks']:{items:[]},
      };
      return route.fulfill({status:data[p] ? 200 : 404,json:data[p] || {}});
    });
    const button = name => page.getByRole('button',{name,exact:true});
    const choices = page.locator('.preparation-choices');
    const pick = n => choices.getByRole('checkbox').nth(n);
    const fields = page.locator('.meeting-preparation-edit');
    const summary = page.locator('#meeting-summary');
    const save = button('마무리 저장');
    const goto = async () => {
      await page.goto(origin+path+'/finalize');
      await summary.fill('이번 주에는 각자 기억에 남은 장면을 나눴어요.');
      if (mobile) await button('다음 회차').click();
      await page.locator('[data-ai-title]').fill('토요 독서 모임 · 9회차');
      if (mobile) await button('준비').click();
    };
    const refresh = async () => {
      const done = page.waitForResponse(response => response.url()===origin+'/api'+path);
      await page.evaluate(()=>document.dispatchEvent(new Event('visibilitychange')));
      await done;
    };
    const fits = async () => assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth),width);
    await goto();
    await choices.waitFor();
    assert.equal(await choices.getByRole('checkbox').count(),3);
    assert.ok(await save.isEnabled());
    await pick(1).check();
    await pick(0).check();
    assert.ok(await save.isDisabled());
    await page.locator('.meeting-finalization-grid form').evaluate(form => form.requestSubmit());
    assert.equal(writes.length,0);
    await page.evaluate(async()=>{
      document.activeElement.blur();
      await document.fonts.ready;
      window.scrollTo(0,0);
      await new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(done)));
    });
    if (!mobile) await choices.evaluate(el=>el.scrollIntoView({block:'center'}));
    await button('선택한 2개 추가').waitFor();
    await fits();
    const nav = await page.locator('.workspace-nav').boundingBox();
    const bounds = await save.boundingBox();
    for (const control of await page.locator('.preparation-choices label,.preparation-picker-actions button,.finalize-actions button').all()) {
      await control.waitFor();
      assert.ok((await control.boundingBox()).height>=44);
    }
    if (width===390) assert.ok(bounds.y+bounds.height<=nav.y);
    await page.screenshot({path:resolve(out,'reuse-'+width+'.png'),animations:'disabled'});
    if (mobile) {
      await button('요약').click();
      assert.ok(await save.isDisabled());
      await button('준비').click();
    }
    await refresh();
    await button('선택한 2개 추가').click();
    const first = fields.first().getByRole('textbox');
    await fields.first().and(page.locator(':focus')).waitFor();
    assert.equal(await fields.count(),2);
    assert.equal(await first.inputValue(),titles[0]);
    assert.equal(await fields.nth(1).getByRole('textbox').inputValue(),titles[1]);
    assert.ok(await pick(0).isDisabled());
    assert.equal(await fields.first().getByRole('combobox').inputValue(),'');
    assert.equal(await fields.locator('input[type=datetime-local]').count(),0);
    assert.equal(writes.length,0);
    await fields.first().evaluate(el=>el.scrollIntoView({block:'start'}));
    await page.screenshot({path:resolve(out,'added-'+width+'.png'),animations:'disabled'});
    await fits();
    await fields.nth(1).getByRole('combobox').selectOption(members[2].membershipId);
    await button('직접 입력').click();
    await fields.last().getByRole('textbox').and(page.locator(':focus')).waitFor();
    await fields.last().getByRole('textbox').fill('새 준비');
    await refresh();
    await fields.last().waitFor();
    await save.click();
    await button('저장 결과 확인').click();
    await button('내 저장 결과 다시 확인').click();
    await page.locator('#next-meeting-info').waitFor();
    assert.equal(writes.length,2);
    assert.ok(writes[0].key);
    assert.deepEqual(writes[1],writes[0]);
    assert.deepEqual(writes[0].body.nextMeeting.preparations,[titles[0],titles[1],'새 준비'].map((title,i)=>({
      title,assigneeMembershipId:i===1?members[2].membershipId:null,dueKind:'MEETING_START',fixedDueAt:null,
    })));
    assert.ok(!JSON.stringify(writes).includes('개인 메모 표식'));
    console.log('PASS',width,'layout, title-only copy, ordering, manual entry, retry and same key');
    if (width===390) {
      current = source;
      await goto();
      await pick(0).check();
      preparations = items.slice(1);
      await refresh();
      await button('사라진 제목 선택 해제').waitFor();
      assert.ok(await save.isDisabled());
      await button('사라진 제목 선택 해제').click();
      assert.ok(await save.isEnabled());
      await pick(0).check();
      await button('직접 입력').click();
      await fields.first().getByRole('textbox').fill(titles[1]);
      assert.ok(await button('선택한 1개 추가').isDisabled());
      await pick(0).uncheck();
      assert.ok(await save.isEnabled());
      await button('준비 삭제').click();
      assert.ok(await pick(0).isEnabled());
      viewer=members[1];
      await refresh();
      await page.getByText('팀장만 회차를 마무리할 수 있어요').waitFor();
      assert.equal(await choices.count(),0);
      viewer=members[0];
      preparations=[];
      await goto();
      await button('준비 추가').click();
      assert.equal(await fields.count(),1);
      assert.equal(await choices.count(),0);
      if (!apple) {
        preparations=Array.from({length:31},(_,n)=>({...items[0],id:id(100+n),title:'준비 '+n+'가'.repeat(100)}));
        await goto();
        await choices.waitFor();
        await fits();
        await choices.getByRole('checkbox').evaluateAll(nodes=>nodes.slice(0,30).forEach(node=>node.click()));
        assert.ok(await pick(30).isDisabled());
        assert.ok(await button('직접 입력').isDisabled());
        await button('선택한 30개 추가').click();
        assert.equal(await fields.count(),30);
        await button('준비 삭제').first().click();
        assert.ok(await pick(30).isEnabled());
        assert.ok(await button('직접 입력').isEnabled());
      }
      assert.equal(writes.length,2);
      console.log('PASS missing sources, manual duplicate, role loss, empty source',apple?'':'and 30-item cap');
    }
    assert.deepEqual(errors,[]);
    await page.close();
  }
} finally { await browser.close(); }
