'use strict';
// Offline, deterministic comparison. No live credentials, properties or quota DB.
const assert = require('node:assert/strict');
const {spawnSync} = require('node:child_process');
const {createHash} = require('node:crypto');
const {readFileSync} = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = name => readFileSync(path.join(__dirname, name), 'utf8');
const hash = data => createHash('sha256').update(data).digest('hex');
const evaluate = vm.runInNewContext(source('alerts.gs') + '\nevaluateQuota');
const MB = 1000000, CAP = 5000 * MB, MIN = 60000, DAY = 1440, N = 31 * 96;
const start = Date.UTC(2026, 11, 1), end = start + 31 * DAY * MIN;
const iso = minute => new Date(start + minute * MIN).toISOString();

// watch.py stamps a dashboard read at poll time. It cannot see bucket timestamps.
const python = `
import json, runpy, sqlite3, sys
assess = runpy.run_path('../watch.py')['assess']
data = json.load(sys.stdin)
db = sqlite3.connect(':memory:')
output = []
for ms, amount in data['observations']:
    now = ms // 1000
    row = assess(db, 'render', data['start'] // 1000, data['end'] // 1000, amount, now, now)
    assert not row['fault'] and row['usedBytes'] == amount
    output.append([row['level'], row['notify']])
db.close()
print(json.dumps(output))
`;

function legacy(polls) {
  const input = JSON.stringify({start, end, observations: polls.map(p => [start + p.minute * MIN, p.bytes])});
  for (const exe of ['python', 'python3']) {
    const run = spawnSync(exe, ['-I', '-B', '-c', python], {input, cwd: __dirname, encoding: 'utf8'});
    if (run.error && run.error.code === 'ENOENT') continue;
    assert.equal(run.status, 0, 'Python 3.11+ and the original watch.py are required');
    return JSON.parse(run.stdout);
  }
  throw new Error('Python 3.11+ required');
}

function candidate(polls) {
  let state = null;
  return polls.map(p => {
    const sample = {start, end, at: start + p.through * MIN, bytes: p.bytes};
    const row = evaluate(state, sample, start + p.minute * MIN);
    assert.ok(row.valid && row.usedBytes === p.bytes);
    state = JSON.parse(JSON.stringify(row.state));
    return [row.level, row.notify];
  });
}

function replay(series, pcOff, cloud, hit85, hit100) {
  const polls = [];
  let scheduled = 0, skipped = 0, pending = 0;
  for (let minute = cloud ? 0 : 20; minute < 31 * DAY; minute += cloud ? 15 : 720) {
    scheduled++;
    if (!cloud && pcOff && minute >= 29 * DAY && minute < 30 * DAY) {
      skipped++;
      continue;
    }
    const through = Math.floor(minute / 60) * 60 - 60;
    if (through <= 0) {
      pending++;
      continue; // The first full hour of this cycle has not yet been published.
    }
    polls.push({minute, through, bytes: series[through / 15]});
  }
  const decisions = cloud ? candidate(polls) : legacy(polls);
  assert.equal(decisions.length, polls.length);
  assert.equal(scheduled, skipped + pending + polls.length);
  const alerts = [];
  let maxGapMin = 0, maxNormalGapMin = 0, maxDistinctGapMin = 0;
  for (let i = 0; i < polls.length; i++) {
    const {minute, through, bytes} = polls[i];
    const [level, event] = decisions[i];
    if (event) alerts.push({checkedAt: iso(minute), through: iso(through), bytes, level, event,
      leadToCapMin: hit100 - minute});
    if (!i) continue;
    const previous = polls[i - 1];
    maxGapMin = Math.max(maxGapMin, minute - previous.minute);
    maxDistinctGapMin = Math.max(maxDistinctGapMin, through - previous.through);
    if (!pcOff || minute < 29 * DAY || previous.minute >= 30 * DAY) {
      maxNormalGapMin = Math.max(maxNormalGapMin, minute - previous.minute);
    }
  }
  const urgent = alerts.find(a => ['urgent', 'danger', 'exhausted'].includes(a.level));
  const depletion = alerts.find(a => a.level === 'exhausted');
  assert.ok(urgent && depletion);
  return {
    scheduled, skippedPcOff: skipped, pending, valid: polls.length,
    distinctHours: new Set(polls.map(p => p.through)).size,
    maxNormalGapMin, maxGapMin, maxDistinctGapMin,
    firstAlertLeadMin: alerts[0].leadToCapMin,
    urgentOrHigherLeadMin: urgent.leadToCapMin,
    urgentBeforeCap: urgent.leadToCapMin > 0,
    first85DetectionLagMin: polls.find(p => p.bytes >= 4250 * MB).minute - hit85,
    capDetectionLagMin: -depletion.leadToCapMin,
    alerts
  };
}

function scenario(pcOff) {
  // k is the number of complete 15-minute intervals. No interpolation or randomness.
  const series = Array.from({length: N + 1}, (_, k) => pcOff
    ? 1500000 * k + 11000000 * Math.min(64, Math.max(0, k - 2808))
    : MB * k + (k >= 2017 ? 3100 * MB : 0));
  const crossed = threshold => series.findIndex(bytes => bytes >= threshold) * 15;
  const hit85 = crossed(4250 * MB), hit100 = crossed(CAP);
  assert.deepEqual([hit85, hit100], pcOff ? [29 * DAY + 420, 29 * DAY + 1320]
    : [21 * DAY + 15, 21 * DAY + 15]);
  const before = replay(series, pcOff, false, hit85, hit100);
  const after = replay(series, pcOff, true, hit85, hit100);
  assert.deepEqual([before.valid, before.maxNormalGapMin, before.maxGapMin], [pcOff ? 59 : 61, 720, pcOff ? 2160 : 720]);
  assert.deepEqual([after.valid, after.distinctHours, after.maxGapMin, after.maxDistinctGapMin], [2968, 742, 15, 60]);
  assert.deepEqual([before.urgentOrHigherLeadMin, after.urgentOrHigherLeadMin],
    pcOff ? [-140, 840] : [-725, -105]);
  assert.equal(after.capDetectionLagMin, pcOff ? 60 : 105);
  return {
    formulaBytes: pcOff ? '1500000*k + 11000000*min(64,max(0,k-2808))'
      : '1000000*k + (k>=2017 ? 3100000000 : 0)',
    pcOffUtc: pcOff ? [iso(29 * DAY), iso(30 * DAY)] : null,
    sourceSha256: hash(JSON.stringify(series)), hit85Utc: iso(hit85), hit100Utc: iso(hit100),
    before, after
  };
}

const report = {
  dataset: 'synthetic-v1', startUtc: iso(0), endExclusiveUtc: iso(31 * DAY), capBytes: CAP,
  intervals: N, source: 'Cumulative bytes at k=0..2976, one point every 15 minutes.',
  publication: 'Each complete UTC hour is published 60 minutes after its end. No first-hour data until 02:00 UTC.',
  before: 'watch.py assess, in-memory SQLite. PC polls at 09:20 and 21:20 KST, skips offline polls.',
  after: 'alerts.gs evaluateQuota, JSON state. Simulated cloud polls every 15 minutes from 00:00 UTC.',
  interpretation: 'Positive lead means before actual cap. Decision time only, no scheduler jitter or mail delivery. Valid includes duplicate published hours. Normal gaps exclude PC outage.',
  hashes: {watchPy: hash(source('../watch.py')), alertsGs: hash(source('alerts.gs'))},
  offlineBurst: scenario(true), instantSpike: scenario(false)
};
process.stdout.write(JSON.stringify(report, null, 2) + '\n');
