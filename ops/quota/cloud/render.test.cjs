const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const read = vm.runInNewContext(fs.readFileSync(__dirname + '/render.gs', 'utf8') + '\nreadRender');
const H = 3600000;
const begin = Date.UTC(2026, 11, 1);
const cfg = { RENDER_IDS: 'srv-alpha', RENDER_KEY: 'token-for-tests' };
const iso = ms => new Date(ms).toISOString();
const noRequest = () => assert.fail('Unexpected request');

// A synthetic REST response including both request bounds, as in the local
// historical series. Only the final settled end-of-hour timestamps count.
function api(change = () => {}) {
  return (url, token) => {
    const u = new URL(url);
    assert.equal(u.origin + u.pathname, 'https://api.render.com/v1/metrics/bandwidth');
    assert.equal(token, cfg.RENDER_KEY);
    assert.ok(!url.includes(token));
    const id = u.searchParams.get('resource');
    const first = Date.parse(u.searchParams.get('startTime'));
    const last = Date.parse(u.searchParams.get('endTime'));
    assert.ok(first < last && last - first <= 168 * H);
    const values = [];
    for (let hour = first; hour <= last; hour += H) {
      values.push({ timestamp: iso(hour), value: id === 'srv-alpha' ? 1.25 : 0.5 });
    }
    const data = [{
      labels: [{ field: 'service', value: id }, { field: 'resource', value: id }],
      unit: 'mb',
      values
    }];
    change(data[0], data, id);
    return data;
  };
}

test('Render ignores both boundaries, including a partial high hour, and respects explicit zero', () => {
  const measure = read(cfg, begin + 4.5 * H, api(row => {
    row.values[0].value = row.values[4].value = 10000;
    row.values[2].value = 0;
    row.values[3].timestamp = '2026-12-01T03:00:00Z';
    row.values.reverse();
  }));
  assert.equal(measure.start, begin);
  assert.equal(measure.end, Date.UTC(2027, 0, 1));
  assert.equal(measure.at, begin + 3 * H);
  assert.equal(measure.bytes, 2500000);
});

test('Render uses the latest common complete hour for two resources with a late last point', () => {
  const config = { ...cfg, RENDER_IDS: 'srv-beta, srv-alpha' };
  const now = begin + 5.5 * H;
  const first = read(config, now, api((row, data, id) => {
    if (id === 'srv-beta') {
      row.unit = 'GB';
      row.values.splice(-2, 1);
    }
  }));
  assert.equal(first.at, begin + 3 * H);
  assert.equal(first.bytes, 3 * (1250000 + 500000000));
  const again = read(config, now, api((row, data, id) => {
    if (id === 'srv-beta') row.unit = 'GB';
  }), first.cursor);
  assert.equal(again.at, begin + 4 * H);
  assert.equal(again.bytes, 4 * (1250000 + 500000000));
});

test('Render never silently changes scope or stores the token', () => {
  const prev = read(cfg, begin + 3 * H, api()).cursor;
  assert.ok(!JSON.stringify(prev).includes(cfg.RENDER_KEY));
  for (const RENDER_IDS of ['', 'srv-alpha,', 'srv-alpha,srv-alpha', 'srv-test&other=1']) {
    assert.throws(() => read({ ...cfg, RENDER_IDS }, begin + 5 * H, noRequest), /RENDER_CONFIG/);
  }
  assert.throws(() => read({ ...cfg, RENDER_IDS: 'srv-beta' }, begin + 5 * H, noRequest, prev), /RENDER_CURSOR/);
  assert.throws(() => read(cfg, begin + 5 * H, noRequest, { ...prev, prior: -1 }), /RENDER_CURSOR/);
});

test('Render rejects mixed totals, unrelated series, duplicate hours and invalid values', () => {
  for (const invalid of [
    (row, data) => data.push(row),
    (row, data) => data.pop(),
    row => row.labels[1].value = 'srv-beta',
    row => row.labels = [],
    row => row.labels.push({ field: 'trafficSource', value: 'http' }),
    row => row.unit = 'Mbps',
    row => row.values.push(row.values[1]),
    row => row.values[1].timestamp = '2026-12-01T01:05:00Z',
    row => row.values[1].timestamp = '2026-11-31T01:00:00Z',
    row => row.values[1].timestamp = '2026-12-01T01:00:00',
    row => row.values[1].value = -0.0000001,
    row => row.values[1].value = Infinity,
    row => row.values[1].value = 1e12,
    row => row.values[1].value = '12.0',
    row => row.values[1].value = null
  ]) assert.throws(() => read(cfg, begin + 6 * H, api(invalid)), /RENDER_DATA/);
});

test('Render rejects interior gaps, missing series and data older than three hours', () => {
  for (const missing of [
    row => row.values.splice(2, 1),
    row => row.values.length = 0,
    row => row.values.splice(-3, 2)
  ]) assert.throws(() => read(cfg, begin + 6.25 * H, api(missing)), /RENDER_GAP/);
  const first = read(cfg, begin + 6 * H, api());
  assert.throws(() => read(cfg, begin + 6.5 * H, api(row => row.values.splice(-2, 1)), first.cursor),
    /RENDER_GAP/);
});

test('Render rereads a bounded window, accepts upward revisions once, rejects regression', () => {
  const now = begin + 89 * H;
  const before = read(cfg, now, api());
  const corrected = api(row => {
    assert.equal(row.values.length, 26);
    row.values[6].value += 10;
  });
  const after = read(cfg, now + H / 4, corrected, before.cursor);
  assert.equal(after.bytes, before.bytes + 10000000);
  assert.equal(after.at, before.at);
  assert.equal(read(cfg, now + H / 2, corrected, after.cursor).bytes, after.bytes);
  assert.throws(() => read(cfg, now + H / 2, api(), after.cursor), /RENDER_DATA/);
});

test('Render rolls through the full month, persists only a compact cursor and resets in UTC', () => {
  let prev;
  for (let h = 2; h < 744; h++) {
    const result = read(cfg, begin + h * H, api(), prev);
    assert.equal(result.bytes, (h - 1) * 1250000);
    const text = JSON.stringify(result.cursor);
    assert.ok(text.length < 300);
    prev = JSON.parse(text);
  }
  const next = Date.UTC(2027, 0, 1);
  assert.throws(() => read(cfg, next + 1.9 * H, noRequest, prev), /RENDER_PENDING/);
  assert.throws(() => read(cfg, next + 2 * H, api(row => row.values.length = 0), prev), /RENDER_PENDING/);
  const fresh = read({ ...cfg, RENDER_BASE_AT: iso(begin), RENDER_BASE_BYTES: '5000000000' },
    next + 2 * H, api(), prev);
  assert.equal(fresh.start, next);
  assert.equal(fresh.bytes, 1250000);
});

test('Render requires an explicit recent UTC baseline after retention, advances it exactly once', () => {
  const now = begin + 650 * H;
  const base = { ...cfg, RENDER_BASE_AT: iso(now - 4 * H), RENDER_BASE_BYTES: '5010000000' };
  for (const invalid of [
    cfg, { ...base, RENDER_BASE_AT: iso(now - 169 * H) },
    { ...base, RENDER_BASE_AT: iso(now - 3.5 * H) },
    { ...base, RENDER_BASE_AT: iso(now + H) },
    { ...base, RENDER_BASE_BYTES: '5.01' }
  ]) assert.throws(() => read(invalid, now, noRequest), /RENDER_BASE_REQUIRED/);
  const first = read(base, now, api());
  assert.equal(first.bytes, 5010000000 + 3 * 1250000);
  assert.equal(read(cfg, now + H, api(), first.cursor).bytes, first.bytes + 1250000);
  assert.throws(() => read({ ...base, RENDER_BASE_AT: iso(now - H) }, now, noRequest), /RENDER_PENDING/);
});

test('Render resumes a six-day interruption or requires a fresh baseline after seven days', () => {
  const before = read(cfg, begin + 150 * H, api());
  const after = read(cfg, begin + 310 * H, api(), before.cursor);
  assert.equal(after.bytes, 309 * 1250000);
  assert.throws(() => read(cfg, begin + 480 * H, noRequest, after.cursor), /RENDER_BASE_REQUIRED/);
});

test('Render preserves HTTP statuses but never includes untrusted transport errors', () => {
  for (const [message, expected] of [['HTTP_403', 'HTTP_403'], [cfg.RENDER_KEY, 'RENDER_ACCESS']]) {
    assert.throws(() => read(cfg, begin + 4 * H, () => { throw Error(message); }),
      error => error.message === expected);
  }
});

test('Render retains measured traffic when two matching responses contain no points',()=>{
  const multi={...cfg,RENDER_IDS:'srv-alpha,srv-beta,srv-gamma'};
  const sparse = api((row, data, id)=>{ if(id!=='srv-alpha') row.values=[]; });
  const first=read(multi,begin+4*H,sparse);
  assert.deepEqual([first.bytes,first.reporting,first.count,first.gaps],[3750000,1,3,6]);
  const next=read(multi,begin+4.25*H,sparse,first.cursor);
  assert.equal(next.gaps,6);
  const filled=read(multi,begin+5*H,api(),next.cursor);
  assert.equal(filled.gaps,0);
  assert.equal(filled.bytes,9000000);
  assert.throws(()=>read(multi,begin+12*H,sparse,filled.cursor),/RENDER_GAP/);
  assert.throws(()=>read(multi,begin+4*H,api(row=>row.values=[])),/RENDER_GAP/);
});

test('Render keeps gaps outside the correction window visible without accumulating duplicates',()=>{
  const multi={...cfg,RENDER_IDS:'srv-alpha,srv-beta'};
  const sparse=api((row,data,id)=>{if(id==='srv-beta')row.values=[];});
  const before=read(multi,begin+30*H,sparse);
  const after=read(multi,begin+31*H,sparse,before.cursor);
  assert.equal(after.gaps,30);
  const filled=read(multi,begin+31*H,api(),after.cursor);
  assert.equal(filled.gaps,6);
  assert.equal(filled.bytes,30*1250000+24*500000);
});
