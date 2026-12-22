import { readFileSync, statSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { qualify } from "./qualify.mjs";

const modes = ["baseline", "soak", "plain", "surge", "probe", "delay", "smoke"];
const reads = ["today", "meeting", "task.read"];
const saves = ["task.create", "task.edit", "prep.capture", "prep.edit", "prep.leader"];
const metrics = ["heapBytes", "gcMillis", "threads", "tempEntries", "poolActive", "poolWaiting",
  "lockWaiters", "aiQueued", "aiOldestSeconds", "pushPaused", "commits"];
const commits = ["tasks", "captures", "chat", "files", "aiJobs", "mockCalls", "teamActions", "hot"];
const maxBytes = 2 * 1024 * 1024;
const number = n => Number.isFinite(n) && n >= 0;
const count = n => Number.isSafeInteger(n) && n >= 0;
const object = value => value !== null && typeof value === "object" && !Array.isArray(value);
const keys = (obj, names) => object(obj) && Object.keys(obj).length === names.length &&
  names.every(name => Object.hasOwn(obj, name));
const total = values => values.reduce((sum, n) => sum + n, 0);
const timestamp = s => /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z$/.test(s) &&
  Number.isFinite(Date.parse(s)) && new Date(s).toISOString().slice(0, 19) === s.slice(0, 19);

// Error messages are constants. Captured text, paths and stack traces never enter the CI report.
class Invalid extends Error {}
function check(ok, label) {
  if (!ok) throw new Invalid(label);
}

function parseRecords(text) {
  const lines = text.trim().split(/\r?\n/).map(s => s.trim()).filter(Boolean);
  let index = 0;
  const next = type => lines[index]?.startsWith(type + " ");
  const take = type => {
    check(next(type), "record sequence");
    return lines[index++].slice(type.length + 1);
  };
  const json = type => {
    const row = JSON.parse(take(type));
    check(object(row), "JSON record");
    return row;
  };
  const fields = (type, names) => {
    const pairs = take(type).split(" ").map(pair => pair.split("="));
    const row = Object.fromEntries(pairs);
    check(pairs.length === names.length && pairs.every(p => p.length === 2) && keys(row, names), "record fields");
    return row;
  };
  function finish() {
    check(/^BUILD SUCCESSFUL(?: in (?:\d+(?:\.\d+)?(?:ms|s|m|h|d) ?)+)?$/.test(lines[index]) &&
      index + 1 === lines.length, "build evidence");
  }
  return { next, json, fields, finish };
}

function schedule(mode) {
  if (mode === "baseline" || mode === "soak")
    return [["warmup", 120, 240], [mode === "baseline" ? "steady" : "soak", 7200, 14400]];
  if (mode === "smoke") return [["before", 50, 100], ["burst", 50, 100], ["after", 50, 100]];
  return [["before", 300, 600], ["burst", 60, mode === "surge" ? 300 : 120], ["after", 300, 600]];
}

// Open-loop ServiceJourneys restarts the fixed shuffle for each phase. Only the
// 120-action control and 240-action warmup include a partial pack.
function deck(planned) {
  const packs = Math.floor(planned / 100);
  const partial = planned === 120 ? [10, 4, 2, 2, 2, 0, 0, 0]
    : planned === 240 ? [12, 7, 9, 5, 3, 2, 1, 1] : Array(8).fill(0);
  const names = ["today", "personalWrite", "teamRead", "chat", "notifications", "meetingWrite", "ai", "files"];
  const journeys = Object.fromEntries([35, 20, 15, 10, 10, 5, 3, 2].map((n, i) => [names[i], n * packs + partial[i]]));
  const tasks = 10 * packs + (planned === 240 ? 4 : planned === 120 ? 2 : 0);
  const files = packs + Number(planned === 240);
  return { journeys, tasks, files, leaders: packs, mockCalls: journeys.ai + files };
}

const statuses = {
  "today.large": [200], "today.medium": [200], "today.ordinary": [200], "today.page": [200],
  meeting: [200], team: [200], "task.create": [201], "task.read": [200], "task.edit": [200],
  "chat.read": [200], "chat.write.other": [204], inbox: [200], "inbox.read": [204],
  "prep.leader.other": [200], "prep.capture.other": [200, 201], "prep.edit.other": [200],
  "file.upload": [201], "file.read": [200], "ai.create": [202], "ai.status": [200],
  "probe.during.read": [200], "probe.during.edit": [200], "probe.after.read": [200], "probe.after.edit": [200]
};

function httpLedger(http, workload, probe, full) {
  const { responses, bytes, milliseconds } = http;
  const counts = Object.create(null);
  for (const [name, amount] of Object.entries(responses)) {
    const [route, code] = name.split("/");
    check(name === route + "/" + code && /^\d{3}$/.test(code) && Object.hasOwn(statuses, route) &&
      statuses[route].includes(Number(code)) && count(amount) && amount > 0, "HTTP outcome");
    counts[route] = (counts[route] ?? 0) + amount;
  }
  check(keys(bytes, Object.keys(counts)) && Object.values(bytes).every(count), "HTTP bytes");
  for (const [name, n] of Object.entries(counts)) {
    const group = name.replace(/\.(?:large|medium|ordinary|other)$/, "");
    if (group !== name) counts[group] = (counts[group] ?? 0) + n;
  }
  const { journeys: j, tasks, files, leaders, mockCalls } = workload;
  const edits = j.personalWrite - tasks;
  const required = {
    today: j.today, team: j.teamRead, meeting: j.teamRead + leaders, inbox: j.notifications,
    "task.create": tasks, "task.edit": edits, "task.read": tasks + 2 * edits,
    "chat.read": j.chat, "chat.write": j.chat, "file.upload": files, "file.read": j.files - files,
    "prep.leader": leaders, "prep.capture": j.meetingWrite - leaders, "prep.edit": j.meetingWrite - leaders,
    "ai.create": j.ai, "probe.during.read": probe ? 2 : 0, "probe.during.edit": probe ? 1 : 0,
    "probe.after.read": probe ? 2 : 0, "probe.after.edit": probe ? 1 : 0
  };
  check(Object.entries(required).every(([k, n]) => (counts[k] ?? 0) === n) &&
    (counts["inbox.read"] ?? 0) <= j.notifications && (counts["today.page"] ?? 0) <= j.today &&
    counts["ai.status"] >= j.ai && counts["ai.status"] <= 90 * j.ai, "HTTP journey totals");
  counts.save = total(saves.map(route => counts[route]));
  check(keys(milliseconds, Object.keys(counts)), "latency series");
  for (const [route, n] of Object.entries(counts)) {
    const m = milliseconds[route];
    check(m?.n === n && [m.p50, m.p95, m.p99].every(number) &&
      m.p50 <= m.p95 && m.p95 <= m.p99, "latency measurements");
  }
  // The pooled nearest-rank quantile must lie within the range of its constituents.
  for (const q of ["p50", "p95", "p99"]) {
    const parts = saves.map(k => milliseconds[k][q]);
    check(milliseconds.save[q] >= Math.min(...parts) && milliseconds.save[q] <= Math.max(...parts),
      "pooled save quantile");
  }
  const routes = {};
  for (const route of [...reads, ...saves]) {
    const { n, p95 } = milliseconds[route];
    check(!full || n >= 100, "insufficient samples");
    const limit = reads.includes(route) ? 500 : 1000;
    check(n < 100 || p95 <= limit, "route p95");
    routes[route] = { n, p95, assessed: n >= 100 };
  }
  const expected = { tasks, captures: responses["prep.capture.other/201"] ?? 0, chat: j.chat,
    files, aiJobs: j.ai, mockCalls, teamActions: j.teamRead + j.chat + j.meetingWrite, hot: 0 };
  const saved = { ok2xx: counts.save, attempts: counts.save, p95: milliseconds.save.p95 };
  return { expected, summary: { http: total(Object.values(responses)), saved, routes } };
}

function resourceSummary(rows, phase, seconds, tick, clock) {
  const cooling = phase === "cooldown";
  // Fixed-delay polling includes query time. Integer seconds can advance by one
  // extra second. Bound gaps and tail coverage, not just the total sample count.
  const tolerance = cooling ? 0 : tick === 1 ? 2 : 1;
  check(rows.length >= seconds / tick - tolerance && rows[0].seconds === 0, "sample coverage");
  let prior = -tick;
  for (const row of rows) {
    const gap = row.seconds - prior;
    check(row.phase === phase && count(row.seconds) && gap >= tick && gap <= tick + Number(!cooling) &&
      metrics.every(k => k === "aiOldestSeconds" ? number(row[k]) : count(row[k])) &&
      row.heapBytes > 0 && row.threads > 0 && row.poolActive <= 4 &&
      row.gcMillis >= clock.gc && row.commits >= clock.commits, "resource sample");
    clock.gc = row.gcMillis;
    clock.commits = row.commits;
    prior = row.seconds;
  }
  check(prior >= seconds - tick - tolerance && prior <= seconds + 45 &&
    (!cooling || rows.length === 12), "sample tail");
  const ranges = {};
  for (const key of metrics) {
    const values = rows.map(r => r[key]);
    ranges[key] = [values[0], Math.min(...values), Math.max(...values), values.at(-1)];
  }
  const peak = rows.find(r => r.aiQueued > 0 && r.aiQueued === ranges.aiQueued[2]);
  const cleared = peak && rows.find(r => r.seconds > peak.seconds && r.aiQueued === 0);
  const oldest = rows.find(r => r.aiOldestSeconds > 0 && r.aiOldestSeconds === ranges.aiOldestSeconds[2]);
  const lastBusy = rows.findLast(r => r.aiQueued > 0);
  const settled = lastBusy && rows.find(r => r.seconds > lastBusy.seconds && r.aiQueued === 0);
  return { samples: rows.length, lastSampleSeconds: prior, ranges,
    aiOldestAtSeconds: oldest?.seconds ?? null, aiZeroAfterLastBusySeconds: settled?.seconds ?? null,
    aiPeakAtSeconds: peak?.seconds ?? null, aiFirstZeroAfterPeakSeconds: cleared?.seconds ?? null,
    aiDrainSeconds: cleared ? cleared.seconds - peak.seconds : null };
}

function recoveryRecord(records, mode) {
  const fields = records.fields("RECOVERY", ["waitMs", "duringSaveReadMs", "afterSaveReadMs"]);
  const result = {};
  for (const [key, value] of Object.entries(fields)) {
    check(/^\d+\.\d{3}$/.test(value) && Number(value) > 0 && Number.isFinite(Number(value)), "recovery timing");
    result[key] = Number(value);
  }
  check(mode === "probe" || result.waitMs >= 9000, "missing injected delay");
  return result;
}

export function observe(mode, text, sha = process.env.GITHUB_SHA) {
  check(modes.includes(mode) && Buffer.byteLength(text) <= maxBytes, "mode or input size");
  const records = parseRecords(text);
  const long = mode === "baseline" || mode === "soak";
  const loadMode = long ? (mode === "baseline" ? "steady" : "soak") : "burst";
  const cohort = records.fields("COHORT", ["seed", "mode", "days", "fingerprint", "smallRollback"]);
  check(cohort.seed === "20261221" && cohort.days === "90" && cohort.mode === loadMode &&
    [cohort.fingerprint, cohort.smallRollback].every(s => /^[a-f0-9]{32}$/.test(s)), "cohort");
  const header = ["start", "mode", "focus", "clients", "startsPerMin", "revision"];
  if (!long) header.push("observation");
  const load = records.fields("LOAD", header);
  check(load.mode === loadMode && load.focus === "spread" && load.clients === "0" && load.startsPerMin === "120" &&
    timestamp(load.start) && (long || load.observation === mode), "load model");
  check(/^(?:[a-f0-9]{40}|[a-f0-9]{64})$/.test(load.revision) &&
    (sha === undefined || load.revision === sha), "commit");
  const sessions = records.fields("SESSIONS", ["signedIn", "pinned"]);
  check(sessions.signedIn === "156" && sessions.pinned === "false", "sessions");
  const phases = {};
  const totals = Object.fromEntries(commits.map(key => [key, 0]));
  const clock = { gc: 0, commits: 0 };
  let recovery = null;
  for (const [phase, seconds, planned] of schedule(mode)) {
    const header = records.fields("PHASE", ["start", "label", "duration", "scheduled"]);
    check(header.label === phase && timestamp(header.start) && header.duration === String(seconds) &&
      header.scheduled === String(planned), "phase schedule");
    const probe = phase === "burst" && ["probe", "delay", "smoke"].includes(mode);
    const samples = [];
    while (records.next("SAMPLE") || records.next("RECOVERY")) {
      if (records.next("SAMPLE")) samples.push(records.json("SAMPLE"));
      else {
        check(probe && recovery === null, "unexpected recovery");
        recovery = recoveryRecord(records, mode);
      }
    }
    check(!probe || recovery !== null, "missing recovery");
    const r = records.json("RESULT");
    check(r.phase === phase && r.scheduledSeconds === seconds && number(r.durationSeconds) &&
      r.durationSeconds >= seconds - 0.05 && r.durationSeconds <= seconds + 45 &&
      r.stop === "none" && r.planned === planned && r.started === planned && r.completed === planned &&
      r.unstarted === 0 && keys(r.unfinished, []) && r.dropped === 0 && r.lateOver100ms === 0 &&
      r.hot === 0 && Array.isArray(r.startedPerSession) && !r.startedPerSession.length, "phase completeness");
    const workload = deck(planned);
    check(keys(r.journeys, Object.keys(workload.journeys)) &&
      Object.entries(workload.journeys).every(([key, n]) => r.journeys[key] === n), "workload mix");
    const { summary, expected } = httpLedger(r.http, workload, probe, planned === 14400);
    for (const key of commits) totals[key] += expected[key];
    const resources = resourceSummary(samples, phase, seconds, long ? 10 : 1, clock);
    check(resources.lastSampleSeconds <= r.durationSeconds, "sample outside phase");
    phases[phase] = { start: header.start, seconds, durationSeconds: r.durationSeconds, planned,
      started: r.started, completed: r.completed, unstarted: r.unstarted, unfinished: 0, dropped: r.dropped,
      lateOver100ms: r.lateOver100ms, ...summary, ...resources };
  }
  if (long) {
    const samples = [];
    while (records.next("SAMPLE")) samples.push(records.json("SAMPLE"));
    phases.cooldown = resourceSummary(samples, "cooldown", 120, 10, clock);
  }
  const backlog = records.json("BACKLOG");
  check(keys(backlog, ["ai", "push_paused"]) && backlog.ai === 0 && count(backlog.push_paused), "backlog");
  const actual = records.fields("COMMITS", commits);
  check(commits.every(key => actual[key] === String(totals[key])), "commit ledger");
  records.finish();
  // CI requires three real, independent baseline jobs. Only the per-run verdict belongs here.
  if (mode === "baseline") {
    const [run] = qualify([text]).runs;
    check(!run.gaps.length && !run.failures.length, "baseline qualification");
  }
  return { mode, commit: load.revision, start: load.start, seed: 20261221,
    fingerprint: cohort.fingerprint, smallRollback: cohort.smallRollback, signedIn: 156, startsPerMin: 120,
    rangeOrder: ["first", "min", "max", "last"], phases, commits: totals, backlog, recovery };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const [, , mode, path] = process.argv;
    check(process.argv.length === 4 && statSync(path).isFile() && statSync(path).size <= maxBytes, "input");
    check(process.env.GITHUB_ACTIONS !== "true" || process.env.GITHUB_SHA, "missing CI commit");
    const text = new TextDecoder("utf-8", { fatal: true }).decode(readFileSync(path));
    const line = "OBSERVATION " + JSON.stringify(observe(mode, text));
    check(Buffer.byteLength(line) <= 8192, "output size");
    console.log(line);
  } catch (error) {
    console.error("Observation rejected (" + (error instanceof Invalid ? error.message : "invalid input") + ").");
    process.exitCode = 1;
  }
}
