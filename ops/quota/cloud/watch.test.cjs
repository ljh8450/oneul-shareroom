const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const bundle = require('./bundle.cjs')();
const hr = 36e5, start = Date.parse('2026-12-01T00:00Z');
const uuid = '12345678-1111-1111-1111-123456789abc';
function properties(data = {}) {
  return {
    data, getProperty: key => data[key] ?? null, getProperties: () => ({...data}),
    setProperties: dict => Object.assign(data, dict), setProperty: (k,v) => { data[k] = v; },
    deleteProperty: key => { delete data[key]; }
  };
}
function fake() {
  const s = properties({
    ALERT_TO: 'owner@example.invalid', RENDER_IDS: 'srv-sample', RENDER_KEY: 'fake-render',
    SUPABASE_ORG: 'sample-org', SUPABASE_TOKEN: 'fake-supa', HEALTHCHECK_ID: uuid
  });
  const u = properties();
  const a = {
    time: start + 4 * hr, nowGB: 3.4, status: 200, mailLimit: 100,
    logs: [], calls: [], mails: [], timers: [], locked: false, pulse: 200
  };
  class Clock extends Date { static now() { return a.time; } }
  const iso = n => new Date(n).toISOString();
  function body(url) {
    const endpoint = new URL(url);
    if (endpoint.host === 'api.render.com') {
      const values = [];
      for (let at = Date.parse(endpoint.searchParams.get('startTime')) + hr;
        at <= Date.parse(endpoint.searchParams.get('endTime')); at += hr) {
        values.push({ timestamp: iso(at), value: 0.5 });
      }
      const id=endpoint.searchParams.get('resource');
      if (a.empty && id!=='srv-sample') values.length=0;
      return [{ labels: [{ field:'service', value:id }], values, unit:'mb' }];
    }
    if (endpoint.pathname.endsWith('/subscription')) {
      return {data:{type:'billing_subscription', id:'sample-org', attributes:{
        plan:{id:'free'}, billing_cycle:{start:iso(start),end:iso(start + 744 * hr)},
        rates:[{meter:'egress',variant:'uncached',effective_to:null,unit:{name:'GB',base_units:1e9},
          included:{scope:'organization',quantity:5e9}}]
      }}};
    }
    const q = Math.round(a.nowGB * 1e9);
    const total = quantity => ({quantity, variants:[{variant:'uncached',quantity}]});
    const end = Date.parse(endpoint.searchParams.get('end_at'));
    const buckets = [];
    for (let t = start; t < end; t += hr) {
      buckets.push({start_at:iso(t),end_at:iso(t+hr),...total(t === start ? q : 0)});
    }
    return {data:{type:'organization_usage_meter', id:'egress', attributes:{
      start_at:iso(start),end_at:iso(end),summary:total(q),buckets,granularity:'hour',aggregation:'sum'
    }}};
  }
  const ctx = {
    Date: Clock, console:{log: line => a.logs.push(line)},
    PropertiesService:{ getUserProperties:()=>u,getScriptProperties:()=>s },
    LockService:{getScriptLock:()=>({tryLock:()=> !a.locked && (a.locked=true),releaseLock:()=>{a.locked=false;}})},
    ScriptApp:{
      getProjectTriggers:()=>a.timers.slice(),
      newTrigger: name => ({timeBased:()=>({everyMinutes:n=>({create:()=>{
        assert.equal(n,15); a.timers.push({getHandlerFunction:()=>name});
      }})})}), deleteTrigger:t=>a.timers.splice(a.timers.indexOf(t),1)
    },
    UrlFetchApp:{fetch:(url,options)=>{
      const host = new URL(url).host;
      a.calls.push({url,host,options});
      const code = host==='api.supabase.com' ? a.status : host==='hc-ping.com' ? a.pulse : 200;
      if (code === -1) throw new Error('sensitive-body ' + url);
      return {getResponseCode:()=>code,getContentText:()=>JSON.stringify(body(url))};
    }},
    MailApp:{getRemainingDailyQuota:()=>a.mailLimit,sendEmail:(to,title,msg)=>a.mails.push({to,title,msg})}
  };
  vm.runInNewContext(bundle,ctx);
  function tick() {a.time+=hr/4; ctx.pollQuota();}
  function activate() {ctx.previewQuota();ctx.startQuota();}
  return {a,s,u,ctx,tick,activate};
}

test('preview is a read-only, redacted check. Activation reuses the snapshot and arms one timer',()=>{
  const {a,s,u,ctx,tick}=fake();
  assert.throws(()=>ctx.startQuota(),/PREVIEW_REQUIRED/);
  ctx.previewQuota();
  assert.equal(a.calls.length,3);
  assert.equal(a.mails.length+a.timers.length,0);
  for (const key of ['RENDER_KEY','SUPABASE_TOKEN','HEALTHCHECK_ID']) assert.ok(!s.data[key] && u.data[key]);
  ctx.startQuota();ctx.startQuota();
  assert.equal(a.mails.length,1);
  assert.match(a.mails[0].msg,/3\.400 GB/);
  assert.equal(a.timers.length,1);
  assert.equal(a.calls.length,4);
  tick();ctx.quotaStatus();
  assert.equal(a.mails.length,1);
  assert.equal(a.calls.length,8);
  assert.doesNotMatch(JSON.stringify([a.mails,a.logs]),/fake-|example-key|12345678|srv-sample|sample-org/);
  for (const {host,url,options} of a.calls) {
    assert.equal(options.followRedirects,false);
    assert.equal(options.method,'get');
    assert.equal(options.payload,undefined);
    const auth = options.headers.Authorization;
    if (host==='hc-ping.com') {assert.equal(url,'https://hc-ping.com/'+uuid);assert.equal(auth,undefined);}
    else if (host==='api.render.com') assert.equal(auth,'Bearer fake-render');
    else {assert.equal(host,'api.supabase.com');assert.equal(auth,'Bearer fake-supa');}
  }
});

test('one outage preserves the other meter, notifies once after 45 min and recovers',()=>{
  const {a,u,tick,activate}=fake();activate();a.status=403;
  tick();tick();assert.equal(a.mails.length,1);
  tick();tick();
  assert.equal(a.mails.length,2);
  assert.match(a.mails[1].msg,/HTTP_403/);
  assert.match(a.mails[1].msg,/마지막 유효값/);
  assert.equal(JSON.parse(u.data.q_render).usedBytes,2000000);
  assert.equal(JSON.parse(u.data.q_supabase).usedBytes,3400000000);
  a.status=200;tick();tick();
  assert.equal(a.mails.length,3);assert.match(a.mails[2].msg,/조회 재개/);
});

test('mail retry survives saved measurement, blocks liveness while pending and deduplicates',()=>{
  const {a,u,tick,activate}=fake();activate();
  a.nowGB=3.5;a.mailLimit=0;
  assert.throws(tick,/MAIL_FAILED/);assert.match(u.data.outbox,/3.500 GB/);
  assert.equal(a.calls.filter(x=>x.host==='hc-ping.com').length,1);
  assert.equal(a.locked,false);
  a.mailLimit=1;tick();tick();
  assert.equal(u.data.outbox,undefined);assert.equal(a.mails.length,2);
  assert.equal(a.calls.filter(x=>x.host==='hc-ping.com').length,3);
});

test('invalid setup, corrupt credential, failed preview or stale snapshot cannot activate',()=>{
  for (const bad of [{ALERT_TO:'a@example.invalid,b@example.invalid'},{HEALTHCHECK_ID:uuid+'?extra'},
    {SUPABASE_ORG:'..'},{RENDER_KEY:'bad\nkey'},{SUPABASE_TOKEN:''}]) {
    const {s,a,ctx}=fake(); Object.assign(s.data,bad);
    assert.throws(()=>ctx.previewQuota());assert.throws(()=>ctx.startQuota());
    assert.equal(a.mails.length+a.timers.length,0);
  }
  const {a,ctx}=fake();a.status=-1;
  assert.throws(()=>ctx.previewQuota(),/PREVIEW_INCOMPLETE/);
  assert.doesNotMatch(a.logs.join(),/sensitive-body|sample-org/);
  a.status=200;ctx.previewQuota();a.time+=hr;
  assert.throws(()=>ctx.startQuota(),/PREVIEW_REQUIRED/);
  assert.equal(a.mails.length+a.timers.length,0);
});

test('heartbeat setup failure and retry never duplicate the test email',()=>{
  const {ctx,a}=fake();ctx.previewQuota();
  a.pulse=-1;assert.throws(()=>ctx.startQuota(),/^Error: HEARTBEAT_FAILED$/);
  assert.equal(a.timers.length,0);
  a.pulse=200;ctx.startQuota();assert.equal(a.mails.length,1);assert.equal(a.timers.length,1);
});

test('guard locking, credential boundaries, destination changes and dedicated rollback',()=>{
  const {ctx,s,a,tick,activate}=fake(); activate();
  a.locked=true;assert.throws(tick,/QUOTA_BUSY/);a.locked=false;
  assert.throws(()=>ctx.quotaGet_('https://api.render.com.bad.example','dummy'),/REQUEST/);
  s.data.ALERT_TO='new@example.invalid';assert.throws(tick,/CONFIG_CHANGED/);
  a.timers.push({getHandlerFunction:()=>'different'});
  const before=a.calls.length;ctx.stopQuota();ctx.stopQuota();tick();
  assert.equal(a.calls.length,before);assert.equal(a.timers.length,1);
  assert.equal(a.timers[0].getHandlerFunction(),'different');
});

test('optional independent check must be explicitly disabled. No check sends a token to another origin',()=>{
  const {ctx,s,a,tick}=fake();delete s.data.HEALTHCHECK_ID;
  assert.throws(()=>ctx.previewQuota(),/CHECK_ID_REQUIRED/);
  s.data.HEALTHCHECK_MODE='disabled';ctx.previewQuota();ctx.startQuota();tick();
  assert.equal(a.calls.filter(x=>x.host==='hc-ping.com').length,0);
});

test('resume after a new risk includes the reason, even when initial test was already sent',()=>{
  const {ctx,a,activate}=fake(); activate(); ctx.stopQuota();
  a.time+=hr; a.nowGB=4.3;
  ctx.previewQuota(); ctx.startQuota(); ctx.startQuota();
  assert.equal(a.mails.length,2);
  assert.match(a.mails[1].msg,/85%/);
  assert.match(a.mails[1].msg,/48시간/);
  assert.doesNotMatch(a.mails[1].title,/시험/);
});

test('turning off the independent check after a stop does not keep pinging the old UUID',()=>{
  const {ctx,a,s,u,activate,tick}=fake(); activate(); tick(); ctx.stopQuota();
  s.data.HEALTHCHECK_MODE='disabled';
  activate();tick();
  assert.equal(u.data.HEALTHCHECK_ID,undefined);
  assert.equal(a.calls.filter(x=>x.host==='hc-ping.com').length,2);
});

test('report warns on an overlapping hour, including on the last known result during outage',()=>{
  const {ctx}=fake();
  const at = start + 3*hr;
  const current = ctx.evaluateQuota(null,{start:start+1234,end:start+744*hr,at,bytes:0},at);
  const missing = ctx.evaluateQuota(current.state,null,at+hr);
  for (const row of [current,missing]) {
    assert.match(ctx.quotaLine_({...row,provider:'supabase',now:at+hr}),/상한 추정치/);
  }
});

test('partial coverage and restoration are visible once per transition',()=>{
  const {ctx,s,a,tick,activate}=fake();
  s.data.RENDER_IDS='srv-sample,srv-second,srv-third';a.empty=true;
  activate();tick();tick();
  assert.equal(a.mails.length,1);
  assert.match(a.mails[0].msg,/부분 합계 · 최근 시간 1\/3개 서비스 관측/);
  a.empty=false; tick();tick();ctx.quotaStatus();
  assert.equal(a.mails.length,2);
  assert.match(a.mails[1].msg,/집계 누락 해소/);
  assert.doesNotMatch(a.logs.at(-1),/부분 합계/);
});
