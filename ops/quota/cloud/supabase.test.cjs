const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname, 'supabase.gs'), 'utf8');
const read = vm.runInNewContext(source + '\nreadSupabase');
const cfg = { SUPABASE_TOKEN: 'fake-only', SUPABASE_ORG: 'sample-org' };
const now = Date.parse('2026-12-03T02:34:56Z');
const start = '2026-12-03T00:00:00Z';
const middle = '2026-12-03T01:00:00Z';
const at = '2026-12-03T02:00:00Z';
const end = '2027-01-03T00:00:00Z';
const root = 'https://api.supabase.com/v2/organizations/sample-org';

function fixture() {
  const rate = {
    meter: 'egress', variant: 'uncached', effective_to: null, price: null,
    unit: { name: 'GB', base_units: 1e9 },
    included: { scope: 'organization', quantity: 5e9 }
  };
  const billing = {
    type: 'billing_subscription', id: 'sample-org',
    attributes: {
      billing_cycle: { start: '2026-12-03T09:00:00+09:00', end },
      plan: { id: 'free' }, rates: [{ ...rate, variant: 'cached' }, rate]
    }
  };
  const row = quantity => ({ quantity, variants: [{ variant: 'uncached', quantity }] });
  const meter = {
    type: 'organization_usage_meter', id: 'egress',
    attributes: {
      start_at: start, end_at: at, granularity: 'hour', aggregation: 'sum',
      summary: row(3414000000),
      buckets: [
        { start_at: start, end_at: middle, ...row(1000000000) },
        { start_at: middle, end_at: at, ...row(2414000000) }
      ]
    }
  };
  const calls = [];
  const get = (url, token) => {
    calls.push({ url, token });
    return { data: calls.length === 1 ? billing : meter };
  };
  return { billing, plan: billing.attributes, rate, meter, usage: meter.attributes, get, calls };
}

test('Supabase omits the project filter, requests uncached to the last full hour and returns bytes', () => {
  const f = fixture();
  const result = read(cfg, now, f.get);
  assert.deepEqual({ ...result }, {
    start: Date.parse(start), end: Date.parse(end), at: Date.parse(at), bytes: 3414000000
  });
  assert.equal(f.calls.length, 2);
  assert.ok(f.calls.every(c => c.token === cfg.SUPABASE_TOKEN));
  assert.equal(f.calls[0].url, root + '/billing/subscription');
  const url = new URL(f.calls[1].url);
  assert.equal(url.origin + url.pathname, root + '/usage/meters/egress');
  assert.deepEqual(Object.fromEntries(url.searchParams), {
    variants: 'uncached', start_at: '2026-12-03T00:00:00.000Z', end_at: '2026-12-03T02:00:00.000Z'
  });
});

test('Supabase excludes cached quantities and never sums a breakdown with its total', () => {
  const { usage, get } = fixture();
  for (const r of [usage.summary, ...usage.buckets]) {
    r.breakdown = [{ key: 'storage', quantity: r.quantity }];
    const cached = r === usage.summary ? 84000000 : 42000000;
    r.variants.unshift({ variant: 'cached', quantity: cached });
    r.quantity += cached;
  }
  assert.equal(read(cfg, now, get).bytes, 3414000000);
});

test('Supabase accepts explicit zero buckets, above-cap totals and precise non-calendar cycles', () => {
  const { usage, plan, get } = fixture();
  usage.summary.quantity = usage.summary.variants[0].quantity = 5000000001;
  usage.buckets[0].quantity = 0;
  usage.buckets[0].variants = [];
  usage.buckets[1].quantity = usage.buckets[1].variants[0].quantity = 5000000001;
  plan.billing_cycle.end = '2027-01-02T23:59:59Z';
  assert.equal(read(cfg, now, get).bytes, 5000000001);
});

test('Supabase checks a clipped day length and leap-day cycle using exact UTC boundaries', () => {
  const { usage, plan, get } = fixture();
  plan.billing_cycle.start = usage.start_at = usage.buckets[0].start_at = '2028-02-27T11:00:00Z';
  plan.billing_cycle.end = '2028-03-27T11:00:00Z';
  usage.granularity = 'day';
  usage.buckets[0].end_at = '2028-02-28T00:00:00Z';
  usage.buckets[1].start_at = '2028-02-29T00:00:00Z';
  usage.end_at = usage.buckets[1].end_at = '2028-02-29T20:00:00Z';
  usage.buckets.splice(1, 0, {
    start_at: usage.buckets[0].end_at, end_at: usage.buckets[1].start_at, quantity: 0, variants: []
  });
  assert.equal(read(cfg, Date.parse('2028-02-29T20:14:33Z'), get).bytes, 3414000000);
});

test('Supabase does not fetch usage before the first completed hour or after expiry', () => {
  for (const [when, code] of [[start, 'SUPABASE_PENDING'], [end, 'SUPABASE_CYCLE']]) {
    const f = fixture();
    assert.throws(() => read(cfg, Date.parse(when), f.get), { message: code });
    assert.equal(f.calls.length, 1);
  }
});

test('Supabase rejects missing config and URLs disguised as organization slugs before any request', () => {
  const f = fixture();
  for (const item of [null, {}, { ...cfg, SUPABASE_TOKEN: ' ' }, { ...cfg, SUPABASE_ORG: '../other' },
    { ...cfg, SUPABASE_ORG: 'https://example.invalid?' }]) {
    assert.throws(() => read(item, now, f.get), { message: 'SUPABASE_CONFIG' });
  }
  assert.equal(f.calls.length, 0);
});

test('Supabase propagates only fixed HTTP status codes, never arbitrary response messages', () => {
  for (const status of ['HTTP_401', 'HTTP_403', 'HTTP_429', 'HTTP_500', 'HTTP_403 secret', cfg.SUPABASE_TOKEN]) {
    for (const failAt of [1, 2]) {
      const f = fixture();
      const get = (...args) => {
        if (f.calls.length + 1 === failAt) throw new Error(status);
        return f.get(...args);
      };
      const message = /^HTTP_\d{3}$/.test(status) ? status : 'SUPABASE_ACCESS';
      assert.throws(() => read(cfg, now, get), { message });
    }
  }
});

test('Supabase rejects ambiguous or changed plan, quota, subscription, scope, scale and cycle', () => {
  const planCases = [
    f => f.billing.id = 'another-org', f => f.plan.plan.id = 'pro', f => f.plan.rates = null,
    f => f.plan.rates.push(f.rate), f => f.rate.variant = 'cached', f => f.rate.unit = null,
    f => f.rate.unit.name = 'GiB', f => f.rate.unit.base_units = 1, f => f.rate.included = null,
    f => f.rate.included.quantity = 5, f => f.rate.included.scope = 'project',
    f => f.rate.effective_to = '2026-12-01T00:00:00Z'
  ];
  const cycleCases = [
    f => f.plan.billing_cycle = null, f => f.plan.billing_cycle.start = '2026-12-03T03:12:00Z',
    f => f.plan.billing_cycle.start = '2026-12-03T00:00:00', f => f.plan.billing_cycle.start = '2026-11-31T00:00:00Z',
    f => f.plan.billing_cycle.end = '2027-01-04T00:00:00Z'
  ];
  for (const [cases, message] of [[planCases, 'SUPABASE_PLAN'], [cycleCases, 'SUPABASE_CYCLE']]) {
    for (const mutate of cases) {
      const f = fixture();
      mutate(f);
      assert.throws(() => read(cfg, now, f.get), { message }, String(mutate));
      assert.equal(f.calls.length, 1);
    }
  }
});

test('Supabase rejects missing, duplicate, mismatched and malformed time buckets or summaries', () => {
  for (const mutate of [
    f => f.meter.id = 'storage_size', f => f.usage.aggregation = 'max',
    f => f.usage.granularity = 'day', f => f.usage.granularity = 'fortnight',
    f => f.usage.summary.quantity = null, f => f.usage.buckets[0].quantity = 0,
    f => f.usage.start_at = middle, f => f.usage.end_at = end, f => f.usage.summary = null,
    f => f.usage.summary.variants = [], f => f.usage.summary.variants[0].variant = 'cached',
    f => f.usage.summary.variants.push(f.usage.summary.variants[0]),
    f => f.usage.buckets = [], f => f.usage.buckets.pop(), f => f.usage.buckets.shift(),
    f => f.usage.buckets.push(f.usage.buckets[1]), f => f.usage.buckets.reverse(),
    f => f.usage.buckets[0].end_at = at, f => f.usage.buckets[1].start_at = at,
    f => f.usage.buckets[1] = null, f => f.usage.buckets[0].variants = [],
    f => f.usage.summary.variants[0].quantity++, f => f.usage.buckets[1].variants[0].quantity--,
    ...[null, -1, 1.5, '3414000000', NaN, Infinity, Number.MAX_SAFE_INTEGER + 1]
      .map(value => f => f.usage.summary.variants[0].quantity = value)
  ]) {
    const f = fixture();
    mutate(f);
    assert.throws(() => read(cfg, now, f.get), { message: 'SUPABASE_USAGE' }, String(mutate));
  }
});

test('a partial first hour preserves the true cycle, bounds the query and waits for the first complete data',()=>{
  const f = fixture();
  const boundary = '2026-12-03T00:12:17Z';
  f.plan.billing_cycle.start = boundary;
  const sample = read(cfg, now, f.get);
  assert.equal(sample.start, Date.parse(boundary));
  assert.equal(new URL(f.calls[1].url).searchParams.get('start_at'),new Date(start).toISOString());
  const early = fixture();
  early.plan.billing_cycle.start = boundary;
  assert.throws(()=>read(cfg,Date.parse(boundary)+1,early.get),/SUPABASE_PENDING/);
  assert.equal(early.calls.length,1);
});
