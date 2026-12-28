// Management API v2 (Alpha). Only the selected organization's subscription and
// usage are read. No project API, database, dashboard cookies or billing writes.
function readSupabase(cfg, now, get) {
  const org = cfg && cfg.SUPABASE_ORG;
  const token = cfg && cfg.SUPABASE_TOKEN;
  if (typeof org !== 'string' || !/^[a-z0-9][a-z0-9_-]{0,127}$/i.test(org) ||
      typeof token !== 'string' || !/^\S+$/.test(token)) {
    throw new Error('SUPABASE_CONFIG');
  }
  const root = 'https://api.supabase.com/v2/organizations/' + org;
  function request(path) {
    try {
      const response = get(root + path, token);
      return response && response.data;
    } catch (error) {
      const code = error && error.message;
      throw new Error(typeof code === 'string' && /^HTTP_[1-5]\d{2}$/.test(code)
        ? code : 'SUPABASE_ACCESS');
    }
  }

  // Reject zone-less and calendar-invalid dates even if Date.parse normalizes them.
  function instant(value) {
    if (typeof value !== 'string' ||
        !/^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/.test(value)) return NaN;
    const day = value.slice(0, 10);
    const midnight = Date.parse(day + 'T00:00:00Z');
    if (!Number.isFinite(midnight) || new Date(midnight).toISOString().slice(0, 10) !== day) return NaN;
    return Date.parse(value);
  }

  // https://supabase.com/docs/reference/api/v2-get-organization-billing-subscription
  // The rate unit defines the scale of *both* included.quantity and meter quantities.
  const sub = request('/billing/subscription');
  const subscription = sub && sub.attributes;
  if (!subscription || sub.type !== 'billing_subscription' || sub.id !== org ||
      !subscription.plan || subscription.plan.id !== 'free' || !Array.isArray(subscription.rates)) {
    throw new Error('SUPABASE_PLAN');
  }
  const rates = subscription.rates.filter(r => r && r.meter === 'egress' && r.variant === 'uncached' &&
    (r.effective_to === null || instant(r.effective_to) > now));
  const rate = rates[0];
  const scales = { GB: 1e9, MB: 1e6, KB: 1e3, B: 1, byte: 1, bytes: 1 };
  if (rates.length !== 1 || !rate.unit || typeof rate.unit.name !== 'string' ||
      !Number.isSafeInteger(rate.unit.base_units) ||
      scales[rate.unit.name] !== rate.unit.base_units ||
      !rate.included || rate.included.scope !== 'organization' || rate.included.quantity !== 5e9) {
    throw new Error('SUPABASE_PLAN');
  }

  const hour = 3600000;
  const day = 24 * hour;
  const cycle = subscription.billing_cycle || {};
  const start = instant(cycle.start);
  const end = instant(cycle.end);
  const at = Math.floor(now / hour) * hour;
  // API windows are whole hours. Keep the true billing boundaries and label
  // the first overlapping hour as a conservative estimate in quotaLine_.
  if (!Number.isSafeInteger(now) || !(start <= now && now < end) ||
      end - start < 28 * day - 1000 || end - start > 31 * day) {
    throw new Error('SUPABASE_CYCLE');
  }
  if (at <= start) throw new Error('SUPABASE_PENDING');
  const from = Math.floor(start / hour) * hour;

  // https://supabase.com/docs/reference/api/v2-get-organization-usage-meter
  // No project_refs filter, so the summary covers the whole organization.
  const iso = ms => encodeURIComponent(new Date(ms).toISOString());
  const meter = request('/usage/meters/egress?variants=uncached&start_at=' + iso(from) + '&end_at=' + iso(at));
  const usage = meter && meter.attributes;
  if (!usage || meter.type !== 'organization_usage_meter' || meter.id !== 'egress' ||
      usage.aggregation !== 'sum' || instant(usage.start_at) !== from || instant(usage.end_at) !== at ||
      !Array.isArray(usage.buckets) || !['hour', 'day'].includes(usage.granularity)) {
    throw new Error('SUPABASE_USAGE');
  }

  const amount = n => Number.isSafeInteger(n) && n >= 0;
  function uncached(row, isBucket) {
    if (!row || !amount(row.quantity) || !Array.isArray(row.variants)) {
      throw new Error('SUPABASE_USAGE');
    }
    // A present but empty time bucket is explicitly zero. An absent one is never a zero.
    if (isBucket && row.quantity === 0 && row.variants.length === 0) return 0;
    const variants = row.variants.filter(v => v && v.variant === 'uncached');
    if (variants.length !== 1 || row.variants.some(v => !v || !amount(v.quantity)) ||
        row.variants.reduce((sum, v) => sum + v.quantity, 0) !== row.quantity) {
      throw new Error('SUPABASE_USAGE');
    }
    return variants[0].quantity;
  }
  const bytes = uncached(usage.summary, false);
  const step = usage.granularity === 'hour' ? hour : day;
  let next = from;
  let total = 0;
  for (const bucket of usage.buckets) {
    // The API clips the first and last UTC bucket to the requested interval.
    const stop = Math.min(at, (Math.floor(next / step) + 1) * step);
    if (!bucket || next >= at || instant(bucket.start_at) !== next || instant(bucket.end_at) !== stop) {
      throw new Error('SUPABASE_USAGE');
    }
    total += uncached(bucket, true);
    next = stop;
  }
  if (next !== at || total !== bytes) throw new Error('SUPABASE_USAGE');
  return { start, end, at, bytes };
}
