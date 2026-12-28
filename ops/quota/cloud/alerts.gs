/**
 * One meter, one state. All times are UTC epoch milliseconds. The poll time
 * and the end of the provider's last complete bucket are different clocks.
 * No network, storage, mail or ambient clock reads in the policy.
 */
function evaluateQuota(prev, sample, now) {
  const HOUR = 3600000, DAY = 24 * HOUR, CAP = 5000000000;
  const levels = ['normal', 'watch', 'warning', 'urgent', 'danger', 'exhausted'];
  const old = prev || {};
  const known = old.at != null;
  const prior = old.level || 'normal';
  const timestamp = t => Number.isSafeInteger(t) && t >= 0 && t <= 8640000000000000;
  if (!timestamp(now)) throw new Error('QUOTA_CLOCK');

  function result(state, notify, fault, dailyBytes, projectedBytes, exhaustAt) {
    const used = state.usedBytes == null ? null : state.usedBytes;
    return {
      state, notify, fault, valid: fault == null,
      level: state.level || 'normal', reasons: state.reasons || [],
      start: state.start == null ? null : state.start,
      end: state.end == null ? null : state.end,
      at: state.at == null ? null : state.at,
      usedBytes: used, remainingBytes: used == null ? null : Math.max(0, CAP - used),
      dailyBytes, projectedBytes, exhaustAt
    };
  }

  function missing(code) {
    // Time from the last successful poll, or the first failure on a cold start.
    const since = old.missingSince != null ? old.missingSince :
      (old.checkedAt == null ? now : old.checkedAt);
    const alerted = !!old.alerted || now - since >= 45 * 60000;
    const state = Object.assign({}, old, {
      checkedAt: Math.max(now, old.checkedAt || 0), missingSince: since, alerted
    });
    return result(state, alerted && !old.alerted ? 'check-data' : null, code, null, null, null);
  }

  if (old.checkedAt > now) return missing('out-of-order');
  if (!sample) return missing('unavailable');
  const {start, end, at, bytes} = sample;
  if (![start, end, at].every(timestamp) || end - start < 28 * DAY - 1000 ||
      end - start > 31 * DAY || at < start || now >= end) {
    return missing('inconsistent-cycle');
  }
  if (at > now || now - at > 3 * HOUR) return missing('stale-or-future');
  if (!Number.isSafeInteger(bytes) || bytes < 0) return missing('invalid-counter');
  const rollover = known && start >= old.end;
  const sameCycle = known && !rollover;
  if (sameCycle && (old.start !== start || old.end !== end)) return missing('inconsistent-cycle');
  if (sameCycle && at < old.at) return missing('out-of-order');
  // A later poll may revise the same published hour upward. Never accept a
  // smaller cumulative value or two different amounts at the same poll time.
  if (sameCycle && (bytes < old.usedBytes ||
      (now === old.checkedAt && at === old.at && bytes !== old.usedBytes))) {
    return missing('counter-conflict');
  }

  const reasons = [];
  const limits = [70, 80, 85, 90, 100];
  const band = limits.filter(p => bytes >= CAP * p / 100).length;
  if (band) reasons.push('used-' + limits[band - 1]);
  const left = Math.max(0, CAP - bytes);
  const windowMs = end - at;
  const history = sameCycle ? old.history.filter(p => at - p[0] <= 36 * HOUR) : [];
  let daily = null, recent = null;
  for (const point of history) {
    const age = at - point[0];
    if (age >= HOUR && age <= 18 * HOUR) recent = point;
    if (age >= 18 * HOUR && (!daily || Math.abs(age - DAY) <= Math.abs(at - daily[0] - DAY))) {
      daily = point;
    }
  }

  let dailyBytes = null, projectedBytes = null, exhaustAt = null;
  let dayRank = 0, burst = false;
  const priorReasons = sameCycle ? old.reasons : [];
  const carryUntil = sameCycle && old.carryUntil != null ? old.carryUntil : at + DAY;
  if (daily) {
    const span = at - daily[0], delta = bytes - daily[1];
    const rate = delta * DAY / span;
    dailyBytes = Math.floor(rate);
    projectedBytes = bytes + Math.floor(delta * windowMs / span);
    if (rate > 145000000) {
      reasons.push('rate-over-145MB');
      dayRank = 1;
    }
    if (left && delta * windowMs >= left * span) {
      reasons.push('forecast-limit');
      exhaustAt = at + Math.floor(left * span / delta);
      dayRank = left * span <= delta * 2 * DAY ? 3 : 1;
    }
  } else if (sameCycle && old.dayRank && at < carryUntil) {
    // Keep the warning, but never a stale ETA, for at most one day after a gap.
    dayRank = old.dayRank;
    reasons.push(...priorReasons.filter(r => r === 'rate-over-145MB' || r === 'forecast-limit'));
  }
  // A short spike never becomes a month-long projection.
  if (recent && left) {
    const span = at - recent[0], delta = bytes - recent[1];
    if (delta * Math.min(windowMs, 2 * DAY) >= left * span) {
      burst = true;
      const eta = at + Math.floor(left * span / delta);
      exhaustAt = Math.min(exhaustAt == null ? eta : exhaustAt, eta);
    }
  } else if (!daily && left && at < carryUntil && priorReasons.includes('near-term-limit')) {
    burst = true;
  }
  if (burst) reasons.push('near-term-limit');
  if (exhaustAt != null && exhaustAt - at <= 2 * DAY) reasons.push('within-48h');
  const gap = known && at - old.at > 36 * HOUR;
  if (gap) reasons.push('observation-gap');

  // Keep at most 145 pairs, even if a trigger is duplicated. Store neither
  // response payloads nor provider cursors in the policy history.
  const slot = t => Math.floor(t / (HOUR / 4));
  if (history.length && slot(history[history.length - 1][0]) === slot(at)) history.pop();
  history.push([at, bytes]);
  const rank = Math.max(band, dayRank, burst ? 3 : 0);
  const level = levels[rank];
  const state = {start, end, at, usedBytes: bytes, checkedAt: now, level, reasons, history, dayRank};
  if (!daily && (dayRank || (!recent && burst))) state.carryUntil = carryUntil;
  // Velocity can put a meter in urgent before its first usage threshold.
  // Do not swallow those crossings, or a new near-term ETA at an already high level.
  const newRisk = left > 0 && reasons.some(r =>
    r !== 'near-term-limit' && r !== 'observation-gap' && !priorReasons.includes(r));
  let notify = null;
  if (rank > (rollover ? 0 : levels.indexOf(prior)) || newRisk) notify = 'escalation';
  else if (rollover) notify = 'new-cycle';
  else if (old.alerted || gap) notify = 'data-restored';
  else if (rank < levels.indexOf(prior)) notify = 'recovery';
  return result(state, notify, null, dailyBytes, projectedBytes, exhaustAt);
}
