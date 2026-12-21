import assert from "node:assert/strict";
import test from "node:test";
import { qualify } from "./qualify.mjs";

function run(i, change = () => {}) {
  const records = [
    'COHORT seed=20261221 days=90 fingerprint=' + 'a'.repeat(32),
    'LOAD start=2026-01-0' + i + 'T00:00:00Z mode=steady focus=hot clients=0 startsPerMin=300 revision=' + '1'.repeat(40)
  ];
  for (const phase of ["warmup","steady","cooldown"]) {
    const duration = phase === "steady" ? 2000 : 120;
    for (let seconds=0;seconds<duration;seconds+=10) {
      records.push("SAMPLE "+JSON.stringify({ phase, seconds, poolActive:1, poolWaiting:0, lockWaiters:0,
        aiQueued:0, heapBytes:1000000, gcMillis:0 }));
    }
    if (phase === "cooldown") break;
    const started = duration*5, pack = started/100;
    const result = {
      phase, started, completed:started, planned:started, scheduledSeconds:duration, durationSeconds:duration,
      stop:"none", dropped:0, lateOver100ms:0, unfinished:{}, unstarted:0, startedPerSession:[],
      journeys: { today:35*pack,personalWrite:20*pack,teamRead:15*pack,chat:10*pack,notifications:10*pack,
        meetingWrite:5*pack,ai:3*pack,files:2*pack },
      hot:24*pack,
      http:{ milliseconds:{},responses:{} }
    };
    for (const [key,n] of Object.entries({ today:35, meeting:16, "task.read":30, "task.create":10, "task.edit":10,
        "prep.capture":4, "prep.edit":4, "prep.leader":1, team:15, "ai.create":3 })) {
      result.http.milliseconds[key] = { n:n*pack, p95:500 };
      result.http.responses[key+"/200"] = n*pack;
    }
    if (phase === "steady") change(result);
    records.push("RESULT "+JSON.stringify(result));
  }
  records.push('BACKLOG {"ai":0,"push_paused":1}',
    "COMMITS tasks=1060 captures=10 chat=1060 files=106 aiJobs=318 mockCalls=424 teamActions=3180 hot=2544",
    "BUILD SUCCESSFUL in 35m");
  return records.join("\n");
}

test("requires three distinct runs from the same source and conditions", () => {
  const logs = [run(1),run(2),run(3)];
  assert.equal(qualify(logs).status,"pass");
  assert.equal(qualify(logs.slice(1)).status,"inconclusive");
  assert.equal(qualify([logs[0],logs[1],logs[1]]).status,"inconclusive");
  assert.equal(qualify([logs[0],logs[1],logs[2].replace("revision=1","revision=2")]).status,"inconclusive");
  assert.throws(() => qualify([""]));
});

test("sample size or generator delay prevents a pass", () => {
  for (const f of [r => r.http.milliseconds.meeting.n = 99, r => r.lateOver100ms++])
    assert.equal(qualify([run(1),run(2),run(3,f)]).status,"inconclusive");
});

test("refuses a failed run, missing start, unexpected status, backlog or slow route", () => {
  for (const f of [r => r.completed--, r => r.unstarted++, r => r.http.responses["meeting/500"] = 1,
      r => r.hot--, r => r.http.milliseconds.meeting.n++,
      r => { r.journeys.today++; r.journeys.notifications--; },
      r => r.http.milliseconds.meeting.p95 = 500.001, r => r.http.milliseconds["prep.edit"].p95 = 1001])
    assert.equal(qualify([run(1),run(2),run(3,f)]).status,"fail");
  assert.equal(qualify([run(1),run(2),run(3).replace('"ai":0,','"ai":1,')]).status,"fail");
  assert.equal(qualify([run(1),run(2),run(3).replace("BUILD SUCCESSFUL","BUILD FAILED")]).status,"fail");
});
