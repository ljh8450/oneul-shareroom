import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

// Gate the service journeys, not the setup traffic or the experiments with injected faults.
const targets = {
  today: 500, meeting: 500, "task.read": 500,
  "task.create": 1000, "task.edit": 1000, "prep.capture": 1000,
  "prep.edit": 1000, "prep.leader": 1000
};

function summarize(log) {
  const lines = log.split(/\r?\n/).map(s => s.trim());
  const matching = type => lines.filter(s => s.startsWith(type + " ")).map(s => s.slice(type.length + 1));
  const single = type => {
    const entries = matching(type);
    if (entries.length !== 1) throw new Error("Expected one " + type + " record");
    return entries[0];
  };
  const fields = type => Object.fromEntries(single(type).split(" ").map(s => s.split("=")));
  const { seed, fingerprint, days } = fields("COHORT");
  const { start, mode, focus, clients, startsPerMin, revision } = fields("LOAD");
  const proportions = { today:35, personalWrite:20, teamRead:15, chat:10, notifications:10,
    meetingWrite:5, ai:3, files:2 };
  const results = matching("RESULT").map(s => JSON.parse(s));
  const samples = matching("SAMPLE").map(s => JSON.parse(s));
  const [warmup, steady] = results;
  if (mode !== "steady" || results.length !== 2 || warmup.phase !== "warmup" || steady.phase !== mode)
    throw new Error("Expected one complete steady run");
  const failures = [];
  const gaps = [];
  if (!lines.some(line => /^BUILD SUCCESSFUL\b/.test(line)) || lines.some(line => /^BUILD FAILED\b/.test(line)))
    failures.push("build");
  if (!Number.isFinite(Date.parse(start)) || !/^(?:[0-9a-f]{40}|[0-9a-f]{64})$/.test(revision)) gaps.push("revision/time");
  if (seed !== "20261221" || days !== "90" || !/^[0-9a-f]{32}$/.test(fingerprint)) gaps.push("cohort");
  if (!["spread","hot"].includes(focus)) gaps.push("focus");
  const closed = clients !== "0";
  if (closed ? !["5","20","50"].includes(clients) || startsPerMin !== "0"
             : !["30","120","300"].includes(startsPerMin)) gaps.push("load model");
  if (closed && (fields("SESSIONS").signedIn !== clients || fields("SESSIONS").pinned !== "true"))
    gaps.push("client identity");
  if (warmup.scheduledSeconds !== 120 || !Number.isInteger(steady.scheduledSeconds)
      || steady.scheduledSeconds < 600 || steady.scheduledSeconds > 7200) gaps.push("observation window");
  if (samples.filter(s => s.phase === "cooldown").length !== 12) gaps.push("cooldown");

  let attempts = 0;
  for (const result of results) {
    const { stop, started, completed, planned, unfinished, unstarted, dropped, lateOver100ms, phase,
            durationSeconds, scheduledSeconds, startedPerSession, journeys, http } = result;
    if (stop !== "none" || Object.keys(unfinished).length !== 0 || dropped !== 0
        || !Number.isInteger(started) || started <= 0 || started !== completed
        || Object.values(journeys).reduce((a,b) => a+b,0) !== started) failures.push(phase + " incomplete");
    if (closed ? planned !== null || unstarted !== null || startedPerSession.length !== Number(clients)
        || startedPerSession.some(n => !Number.isInteger(n) || n <= 0)
        || startedPerSession.reduce((a,b) => a+b,0) !== started
        : unstarted !== 0 || planned !== started || planned !== startsPerMin*scheduledSeconds/60)
      failures.push(phase + " schedule mismatch");
    if (lateOver100ms !== 0) gaps.push(phase + " generator lag");
    if (!closed && started % 100 === 0) {
      if (Object.entries(proportions).some(([key,count]) => journeys[key] !== started*count/100))
        failures.push(phase + " workload distribution");
      if (result.hot !== (focus === "hot" ? started*24/100 : 0)) failures.push(phase + " team focus");
    }
    const observed = samples.filter(s => s.phase === phase);
    if (!(durationSeconds >= scheduledSeconds - 0.05)
        || observed.length < Math.floor(scheduledSeconds / 10) - 1
        || !observed.every(s => ["poolActive","poolWaiting","lockWaiters","aiQueued","heapBytes","gcMillis"]
          .every(k => Number.isFinite(s[k])))) gaps.push(phase + " monitoring");
    let requests = 0, serverErrors = 0, unexpected = 0;
    for (const [key,count] of Object.entries(http.responses)) {
      const code = Number(key.split("/").at(-1));
      if (!Number.isInteger(count) || count <= 0 || !Number.isInteger(code)) throw new Error("Invalid HTTP ledger");
      requests += count;
      if (code >= 500 && code < 600) serverErrors += count;
      if (code < 200 || code >= 300) unexpected += count;
    }
    if (requests < started || serverErrors/requests >= 0.005 || unexpected !== 0) failures.push(phase + " HTTP");
    if (phase === mode) attempts = requests;
  }
  if (JSON.parse(single("BACKLOG")).ai !== 0) failures.push("unfinished AI");
  const commits = fields("COMMITS");
  const sum = field => results.reduce((n,r) => n + (r.journeys[field] ?? 0), 0);
  if (Number(commits.teamActions) !== sum("teamRead") + sum("chat") + sum("meetingWrite")
      || Number(commits.hot) !== results.reduce((n,r) => n + r.hot, 0)) failures.push("team distribution");
  for (const [field,action] of [["chat","chat"],["aiJobs","ai"]])
    if (Number(commits[field]) !== sum(action)) failures.push(field + " commits");
  if (["tasks","captures","chat","files","aiJobs","mockCalls","teamActions","hot"].some(k => !/^\d+$/.test(commits[k])))
    failures.push("commit evidence");
  const routes = {};
  for (const [name,limit] of Object.entries(targets)) {
    const { n, p95 } = steady.http.milliseconds[name] ?? {};
    routes[name] = { n, p95, limit };
    if (!Number.isInteger(n) || n < 100 || !Number.isFinite(p95) || p95 < 0) gaps.push("samples " + name);
    else {
      const actual = Object.entries(steady.http.responses).reduce((total,[route,count]) => {
        const url = route.split("/")[0].replace(/\.(hot|other|large|medium|ordinary)$/,"");
        return total + (url === name ? count : 0);
      },0);
      if (actual !== n) failures.push("HTTP totals " + name);
      if (p95 > limit) failures.push("p95 " + name);
    }
  }
  return {
    start, condition: { seed, fingerprint, days, revision, mode, focus, clients, startsPerMin, seconds: steady.scheduledSeconds },
    started: steady.started, completed: steady.completed, hot: steady.hot,
    journeys: steady.journeys, attempts, routes, failures, gaps
  };
}

export function qualify(logs) {
  const runs = logs.map(summarize);
  const gaps = [];
  if (runs.length !== 3 || new Set(runs.map(run => run.start)).size !== 3) gaps.push("three independent runs required");
  if (new Set(runs.map(run => JSON.stringify(run.condition))).size !== 1) gaps.push("conditions differ");
  const status = runs.some(run => run.failures.length) ? "fail"
    : gaps.length || runs.some(run => run.gaps.length) ? "inconclusive" : "pass";
  return { status, gaps, runs };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const logs = process.argv.slice(2).map(path => {
      const buffer = readFileSync(path);
      return buffer.toString(buffer[0] === 0xff && buffer[1] === 0xfe ? "utf16le" : "utf8");
    });
    const report = qualify(logs);
    console.log(JSON.stringify(report, null, 2));
    process.exitCode = { pass: 0, fail: 1, inconclusive: 2 }[report.status];
  } catch {
    console.error("Expected complete steady logs. Partial, unreadable or mismatched records cannot qualify.");
    process.exitCode = 1;
  }
}
