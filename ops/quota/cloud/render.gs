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
  // A successful response with matching labels may contain no points for
  // an idle service. Prefer a complete hour, then use an explicit partial sum.
  const complete = t => series.every(s => s.has(t));
  const at = complete(cutoff) || (!complete(cutoff - hour) && series.some(s => s.has(cutoff)))
    ? cutoff : cutoff - hour;
  if (at === start) throw new Error('RENDER_PENDING');
  if (at <= from || (resume && at < prev.at) || !series.some(s => s.has(at))) {
    throw new Error('RENDER_GAP');
  }
  let bytes = prior;
  const overlap = resume && from === prev.from;
  let gaps = resume ? (overlap ? prev.frozenGaps : prev.gaps) || 0 : 0;
  const cursor = { start, scope, from, prior, at, frozenGaps:gaps };
  const recent = ids.map(() => 0);
  for (let t = from + hour; t <= at; t += hour) {
    for (const [i,points] of series.entries()) {
      if (!points.has(t)) {
        if (series.length === 1) throw new Error('RENDER_GAP');
        gaps++;
        continue;
      }
      const amount = points.get(t);
      bytes += amount;
      if (t > at - 24 * hour) recent[i] += amount;
    }
    if (t === at - 24 * hour) {
      cursor.from = t;
      cursor.prior = bytes;
      cursor.frozenGaps = gaps;
    }
  }
  // A new hour from a busy service must not mask a previously counted
  // service dropping out of the overlapping window.
  if (overlap && prev.recent) {
    series.forEach((points,i) => {
      let seen = 0;
      for (const [time,n] of points) if (time <= prev.at) seen += n;
      if (seen < prev.recent[i]) throw new Error('RENDER_GAP');
    });
  }
  if (!amount(bytes) || (resume && bytes < prev.bytes)) throw new Error('RENDER_DATA');
  cursor.bytes = bytes;
  cursor.gaps = gaps;
  if (series.length > 1) cursor.recent = recent;
  return { start, end, at, bytes, cursor, gaps, reporting:series.filter(s => s.has(at)).length, count:ids.length };
}
