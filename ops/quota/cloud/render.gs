// Estimated traffic for configured services. Never treat this as workspace Billing.
// https://render.com/docs/service-metrics#outbound-bandwidth
function readRender(cfg, now, get, prev) {
  const hour = 3600000;
  const ids = cfg && typeof cfg.RENDER_IDS === 'string'
    ? cfg.RENDER_IDS.split(',').map(id => id.trim()).sort() : [];
  if (!ids.length || ids.length > 25 || new Set(ids).size !== ids.length ||
      ids.some(id => !/^srv-[a-z0-9]{1,64}$/.test(id)) ||
      typeof cfg.RENDER_KEY !== 'string' || !/^\S+$/.test(cfg.RENDER_KEY)) {
    throw new Error('RENDER_CONFIG');
  }
  const scope = ids.join(',');
  const date = new Date(now);
  const start = Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), 1);
  const end = Date.UTC(date.getUTCFullYear(), date.getUTCMonth() + 1, 1);
  // One point covers the preceding hour. Publication takes about an hour.
  const cutoff = Math.floor(now / hour) * hour - hour;
  if (cutoff <= start) throw new Error('RENDER_PENDING');
  const amount = n => Number.isSafeInteger(n) && n >= 0;
  const aligned = t => Number.isSafeInteger(t) && t % hour === 0;
  function stamp(s) {
    if (typeof s !== 'string' || !/^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):00:00(?:\.0+)?Z$/.test(s)) return NaN;
    const ms = Date.parse(s);
    return aligned(ms) && new Date(ms).toISOString().slice(0, 13) === s.slice(0, 13) ? ms : NaN;
  }

  // Freeze older hours and recompute the most recent 24 hours on every read.
  // Keep both prefixes so a long interruption can still use the 7-day history.
  let from = start, prior = 0;
  if (prev && (!aligned(prev.start) || prev.start > start)) throw new Error('RENDER_CURSOR');
  const resume = prev && prev.start === start;
  if (resume) {
    if (prev.scope !== scope || !aligned(prev.from) || !aligned(prev.at) ||
        !(start <= prev.from && prev.from < prev.at && prev.at <= cutoff) ||
        !amount(prev.prior) || !amount(prev.bytes) || prev.prior > prev.bytes) {
      throw new Error('RENDER_CURSOR');
    }
    const shortGap = now - prev.from <= 168 * hour;
    from = shortGap ? prev.from : prev.at;
    prior = shortGap ? prev.prior : prev.bytes;
  }
  if (now - from > 168 * hour) {
    // Only a dated, explicit operator estimate can fill a history older than Hobby retention.
    const anchor = stamp(cfg.RENDER_BASE_AT);
    const bytes = Number(cfg.RENDER_BASE_BYTES);
    if (!(anchor > from && anchor <= now && now - anchor <= 168 * hour) ||
        !/^\d+$/.test(String(cfg.RENDER_BASE_BYTES)) || !amount(bytes) || bytes < prior) {
      throw new Error('RENDER_BASE_REQUIRED');
    }
    from = anchor;
    prior = bytes;
  }
  if (from >= cutoff) throw new Error('RENDER_PENDING');

  function hours(id) {
    const iso = ms => encodeURIComponent(new Date(ms).toISOString());
    // Request a boundary on either side; never count the in-progress or prior hour.
    const url = 'https://api.render.com/v1/metrics/bandwidth?resource=' + id +
      '&startTime=' + iso(from) + '&endTime=' + iso(cutoff + hour);
    let response;
    try {
      response = get(url, cfg.RENDER_KEY);
    } catch (error) {
      const code = error && error.message;
      throw new Error(typeof code === 'string' && /^HTTP_[1-5]\d{2}$/.test(code)
        ? code : 'RENDER_ACCESS');
    }
    // /bandwidth is already the total. Never add per-source breakdowns.
    const row = Array.isArray(response) && response.length === 1 && response[0];
    const labels = row && Array.isArray(row.labels) ? row.labels : [];
    const scales = { b: 1, bytes: 1, kb: 1e3, mb: 1e6, gb: 1e9 };
    const scale = row && typeof row.unit === 'string' && scales[row.unit.toLowerCase()];
    if (!Number.isFinite(scale) || !Array.isArray(row.values) ||
        !labels.some(l => l && (l.field === 'service' || l.field === 'resource')) ||
        labels.some(l => !l || (l.field === 'trafficSource'
          ? l.value !== 'total' : !['service', 'resource'].includes(l.field) || l.value !== id))) {
      throw new Error('RENDER_DATA');
    }
    const points = new Map();
    for (const p of row.values) {
      const at = stamp(p && p.timestamp);
      if (!aligned(at)) throw new Error('RENDER_DATA');
      if (at <= from || at > cutoff) continue;
      if (points.has(at) || !Number.isFinite(p.value) || p.value < 0 ||
          !amount(Math.round(p.value * scale))) throw new Error('RENDER_DATA');
      points.set(at, Math.round(p.value * scale));
    }
    return points;
  }
  const series = ids.map(hours);
  // Allow one late trailing point, never extrapolate or skip an interior hour.
  const at = series.every(s => s.has(cutoff)) ? cutoff : cutoff - hour;
  if (at === start) throw new Error('RENDER_PENDING');
  if (at <= from || (resume && at < prev.at)) throw new Error('RENDER_GAP');
  let bytes = prior;
  const cursor = { start, scope, from, prior, at };
  for (let t = from + hour; t <= at; t += hour) {
    for (const points of series) {
      if (!points.has(t)) throw new Error('RENDER_GAP');
      bytes += points.get(t);
    }
    if (t === at - 24 * hour) {
      cursor.from = t;
      cursor.prior = bytes;
    }
  }
  if (!amount(bytes) || (resume && bytes < prev.bytes)) throw new Error('RENDER_DATA');
  cursor.bytes = bytes;
  return { start, end, at, bytes, cursor };
}
