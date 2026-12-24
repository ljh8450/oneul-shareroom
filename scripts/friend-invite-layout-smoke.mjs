// node scripts/friend-invite-layout-smoke.mjs <playwright-core/index.mjs> <output directory> [frontend/dist] [--webkit]
import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium, webkit } = await import(pathToFileURL(resolve(process.argv[2])));
const output = resolve(process.argv[3]);
const dist = resolve(process.argv[4] || 'frontend/dist');
const useWebkit = process.argv.includes('--webkit');
const origin = 'https://qa.invalid';
const team = { id:'11111111-1111-4111-8111-111111111111', role:'LEADER', name:'저녁 독서 모임' };
const path = '/teams/' + team.id;
const friends = ['지민','유나','현우','동명이인','동명이인','정말아주긴표시이름도줄을바꿔서온전히볼수있어요','서연'].map((displayName, i) => ({
  displayName, id:'friend' + i, note:i === 4 ? '함께하는 독서 모임' : null, member:i === 6,
}));
const browser = await (useWebkit ? webkit.launch() : chromium.launch({ channel:'chrome' }));
await mkdir(output, { recursive:true });
try {
  for (const width of [320,390]) {
    const tab = await browser.newPage({ viewport:{width,height:844},serviceWorkers:'block' });
    tab.setDefaultTimeout(8500);
    await tab.context().addCookies([{name:'sr_analytics_v1',value:'no',url:origin}]);
    const button = name => tab.getByRole('button',{name,exact:true});
    const errors = [];
    tab.on('pageerror', e => { errors.push(e.message); console.error(e.stack); });
    let reads = 0, writes = 0, invitation = null;
    const keys = [];
    await tab.route('**/*', async route => {
      const request = route.request();
      const url = new URL(request.url()), p = url.pathname;
      if (url.origin !== origin) return route.abort();
      if (request.isNavigationRequest() || p.startsWith('/assets/') || /\.(png|svg)$/.test(p))
        return route.fulfill({path:resolve(dist, request.isNavigationRequest() ? 'index.html' : p.slice(1))});
      const send = (json, status = 200) => route.fulfill({json,status});
      if (p === '/api/me') return send({ id:'qa', displayName:'봄',today:'2026-12-24',timeZone:'Asia/Seoul' });
      if (p === '/api/csrf') return send({headerName:'X-CSRF-TOKEN',token:'qa'});
      if (p === '/api' + path) return send({ team, members:[{membershipId:'leader',accountId:'qa',role:'LEADER',displayName:'봄'}],
        activeInvitationId:invitation,invitedFriendshipId:invitation && 'friend4',invitedFriendName:invitation && '동명이인' });
      if (p === '/api' + path + '/invitees') return ++reads === 1 ? send({},503) : send({viewer:'qa',items:friends});
      if (p === '/api' + path + '/friend-invitations') {
        keys.push(request.headers()['idempotency-key']);
        assert.deepEqual(request.postDataJSON(), {friendshipId:'friend4', replacing:null});
        invitation = 'pending';
        if (++writes === 1) return send({},503);
        return route.fulfill({status:204});
      }
      if (p.endsWith('/meetings')) return send({current:null,recent:[]});
      if (p.endsWith('/board')) return send({goals:[],links:[],cheers:[],today:'2026-12-24'});
      if (p.includes('entitlement')) return send({},503);
      if (/materials|shared-tasks|availability|live-stages|templates|notices|interactions/.test(p))
        return send({viewer:'qa',items:[],unreadCount:0,nextCursor:null});
      return send({},503);
    });
    await tab.goto(origin + path);
    await tab.locator('button[data-view="멤버"]').first().click();
    await tab.locator('button[data-view="초대"]').first().click();
    assert.equal(reads,0);
    await button('친구 초대').click();
    const list = tab.locator('.friend-picker');
    await list.getByRole('button',{name:'다시 시도'}).click();
    await list.getByText('참여 중').waitFor();
    assert.equal(await button('서연 초대').count(),0);
    assert.ok(await list.evaluate(node => node.scrollWidth <= node.clientWidth + 1));
    assert.ok(await tab.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
    await tab.screenshot({path:resolve(output,'picker-' + width + '.png')});
    await tab.getByRole('searchbox').fill('독서');
    await button('동명이인 초대').click();
    await tab.getByRole('dialog').getByText('나만 보는 메모 · 함께하는 독서 모임').waitFor();
    assert.equal(await button('초대장 보내기').getAttribute('class'),'team-primary');
    await tab.screenshot({path:resolve(output,'confirm-' + width + '.png')});
    await button('초대장 보내기').click();
    await tab.getByRole('dialog').getByRole('alert').waitFor();
    await button('초대장 보내기').click();
    await button('링크 초대로 변경').waitFor();
    assert.ok(keys[0] && keys.length === 2 && keys[0] === keys[1]);
    assert.deepEqual(errors,[]);
    await tab.close();
    console.log('PASS', width, 'lazy picker, narrow layout, member exclusion, search, request failure and retry');
  }
} finally { await browser.close(); }
