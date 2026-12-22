import test from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { observe } from "./observe.mjs";

const sha = "3a".repeat(20);
const at = seconds => new Date(Date.UTC(2026, 11, 22) + seconds * 1000).toISOString();
const verdict = (mode, capture) => observe(mode, capture, sha);

// Independent synthetic ledger for the three open-loop lengths plus the two partial packs.
function fixture(mode) {
  const long = ["baseline", "soak"].includes(mode);
  const kind = long ? (mode === "baseline" ? "steady" : "soak") : "burst";
  const lines = [
    "COHORT seed=20261221 mode=" + kind + " days=90 fingerprint=" + "a".repeat(32) + " smallRollback=" + "b".repeat(32),
    "LOAD start=" + at(0) + " mode=" + kind + " focus=spread clients=0 startsPerMin=120 revision=" + sha +
      (long ? "" : " observation=" + mode),
    "SESSIONS signedIn=156 pinned=false"
  ];
  const ledger = { tasks: 0, captures: 0, chat: 0, files: 0, aiJobs: 0, mockCalls: 0, teamActions: 0, hot: 0 };
  const plan = long ? [["warmup", 120], [kind, 7200], ["cooldown", 120]]
    : mode === "smoke" ? [["before", 50], ["burst", 50], ["after", 50]]
    : [["before", 300], ["burst", 60], ["after", 300]];
  let clock = 0;
  for (const [phase, seconds] of plan) {
    const n = seconds * (phase === "burst" && mode === "surge" ? 5 : 2);
    if (phase !== "cooldown") lines.push("PHASE start=" + at(clock) + " label=" + phase +
      " duration=" + seconds + " scheduled=" + n);
    const probing = phase === "burst" && ["smoke", "delay", "probe"].includes(mode);
    for (let s = 0; s < seconds; s += long ? 10 : 1) {
      const busy = s >= 10 && s < 20;
      lines.push("SAMPLE " + JSON.stringify({ phase, seconds: s, heapBytes: 100 + s, gcMillis: clock + s,
        threads: 30, tempEntries: 10, poolActive: 1, poolWaiting: 0, lockWaiters: 0,
        aiQueued: busy ? 2 : 0, aiOldestSeconds: busy ? s / 5 : 0, pushPaused: 4, commits: clock + s }));
    }
    clock += seconds;
    if (phase === "cooldown") continue;
    if (probing) lines.push("RECOVERY waitMs=" + (mode === "probe" ? "650" : "9500") +
      ".123 duringSaveReadMs=35.500 afterSaveReadMs=20.000");
    const packs = n / 100;
    const [today, personalWrite, teamRead, chat, notifications, meetingWrite, ai, files,
      create, leader, upload, voice] = n === 240 ? [82,47,39,25,23,12,7,5,24,2,3,3]
      : n === 120 ? [45,24,17,12,12,5,3,2,12,1,1,1]
      : [35,20,15,10,10,5,3,2,10,1,1,1].map(k => k * packs);
    const capture = meetingWrite - leader;
    const edit = personalWrite - create;
    const responses = {
      "today.ordinary/200": today - 1, "today.large/200": 1, "today.page/200": 1,
      "task.create/201": create, "task.edit/200": edit, "task.read/200": create + edit * 2,
      "team/200": teamRead, "meeting/200": teamRead + leader,
      "chat.read/200": chat, "chat.write.other/204": chat, "inbox/200": notifications,
      "prep.leader.other/200": leader, "prep.capture.other/201": capture, "prep.edit.other/200": capture,
      "ai.create/202": ai, "ai.status/200": ai * 2, "file.upload/201": upload, "file.read/200": files - upload
    };
    if (probing) Object.assign(responses, {
      "probe.during.read/200": 2, "probe.during.edit/200": 1, "probe.after.read/200": 2, "probe.after.edit/200": 1
    });
    const bytes = {};
    const timing = n => ({ n, p50: 10, p95: 30, p99: 80 });
    const milliseconds = { today: timing(today), "chat.write": timing(chat),
      "prep.capture": timing(capture), "prep.edit": timing(capture), "prep.leader": timing(leader),
      save: timing(personalWrite + leader + capture * 2) };
    for (const [key, amount] of Object.entries(responses)) {
      const route = key.split("/")[0];
      bytes[route] = amount * 10;
      milliseconds[route] = timing(amount);
    }
    ledger.tasks += create;
    ledger.captures += capture;
    ledger.chat += chat;
    ledger.files += upload;
    ledger.aiJobs += ai;
    ledger.mockCalls += ai + voice;
    ledger.teamActions += teamRead + chat + meetingWrite;
    lines.push("RESULT " + JSON.stringify({ phase, planned: n, started: n, completed: n, startedPerSession: [],
      unstarted: 0, unfinished: {}, stop: "none", lateOver100ms: 0, dropped: 0, hot: 0,
      scheduledSeconds: seconds, durationSeconds: seconds + 0.01,
      journeys: { today, personalWrite, teamRead, chat, notifications, meetingWrite, ai, files },
      http: { responses, bytes, milliseconds } }));
  }
  lines.push('BACKLOG {"ai":0,"push_paused":4}',
    "COMMITS " + Object.entries(ledger).map(([key, n]) => key + "=" + n).join(" "),
    "BUILD SUCCESSFUL in 2h 4m 10s");
  return lines.join("\n");
}

function change(text, phase, edit) {
  return text.split("\n").map(line => {
    if (!line.startsWith("RESULT ")) return line;
    const data = JSON.parse(line.slice(7));
    if (data.phase === phase) edit(data);
    return "RESULT " + JSON.stringify(data);
  }).join("\n");
}

for (const mode of ["baseline", "soak", "plain", "surge", "probe", "delay", "smoke"]) {
  test("summarizes " + mode + " without exporting raw samples", () => {
    const result = verdict(mode, fixture(mode));
    assert.equal(result.mode, mode);
    assert.equal(result.commit, sha);
    assert.ok(Buffer.byteLength(JSON.stringify(result)) < 8179);
    const event = result.phases.steady ?? result.phases.soak ?? result.phases.burst;
    assert.equal(Object.keys(event.routes).length, 8);
    assert.deepEqual(event.ranges.aiQueued, [0, 0, 2, 0]);
    assert.equal(event.aiDrainSeconds, 10);
    assert.equal(event.aiZeroAfterLastBusySeconds, 20);
    assert.equal(event.aiOldestAtSeconds, result.phases.cooldown ? 10 : 19);
    assert.equal(event.saved.ok2xx, event.saved.attempts);
    assert.equal(event.saved.p95, 30);
    assert.ok(event.http > event.started);
    assert.equal(event.started, mode === "surge" ? 300 : mode === "smoke" ? 100 :
      result.phases.cooldown ? 14400 : 120);
    assert.equal(event.routes["prep.leader"].assessed, !!result.phases.cooldown);
    assert.equal(!!result.recovery, ["probe", "delay", "smoke"].includes(mode));
  });
}

test("requires the matching revision, seed, workload and complete successful run", () => {
  const text = fixture("delay");
  for (const [needle, replacement] of [
    [sha, "f".repeat(40)], ["seed=20261221", "seed=1"], ["days=90", "days=7"],
    ["signedIn=156", "signedIn=1"], ["pinned=false", "pinned=true"], ["startsPerMin=120", "startsPerMin=30"],
    ["focus=spread", "focus=hot"], ["observation=delay", "observation=probe"],
    ["label=after", "label=before"], ["duration=60", "duration=30"], ["scheduled=600", "scheduled=599"],
    ['"ai":0', '"ai":1'], ["COMMITS tasks=", "COMMITS tasks=1"], ["mockCalls=", "mockCalls=1"],
    ["BUILD SUCCESSFUL", "BUILD FAILED"], ["BUILD SUCCESSFUL", "BUILD FAILED\nBUILD SUCCESSFUL"],
    ["9500.123", "8999.999"], ["RECOVERY", "MISSING"], ["COHORT", "COHORT bad\nCOHORT"]
  ]) {
    assert.ok(text.includes(needle));
    assert.throws(() => verdict("delay", text.replace(needle, replacement)));
  }
  assert.throws(() => verdict("smoke", text));
  assert.throws(() => verdict("unknown", text));
  assert.throws(() => verdict("delay", text + "\naccidental raw output"));
});

test("rejects incomplete, failed, delayed and inconsistent ledgers", () => {
  const text = fixture("probe");
  for (const edit of [
    r => r.started--, r => r.completed--, r => r.unstarted++, r => r.unfinished = { 1: "task" },
    r => r.lateOver100ms++, r => r.dropped++, r => r.hot++, r => r.stop = "IOException",
    r => r.journeys.today--, r => r.durationSeconds = 2, r => r.scheduledSeconds--,
    r => r.http.responses["task.edit/500"] = 1, r => r.http.responses["task.read/200"]--,
    r => r.http.responses["probe.during.edit/200"]++, r => delete r.http.bytes.meeting,
    r => delete r.http.milliseconds.save, r => r.http.milliseconds.save.n--,
    r => r.http.milliseconds.save.p95 = 40,
    r => r.http.milliseconds.today.p50 = 80, r => r.http.milliseconds["prep.leader"].p95 = -1
  ]) assert.throws(() => verdict("probe", change(text, "burst", edit)));
});

test("requires complete time coverage and measured resource fields, allowing bounded monitor drift", () => {
  const lines = fixture("smoke").split("\n");
  const omit = (...seconds) => lines.filter(line => !line.startsWith('SAMPLE {"phase":"burst"') ||
    !seconds.includes(JSON.parse(line.slice(7)).seconds)).join("\n");
  assert.equal(verdict("smoke", omit(14, 31)).phases.burst.samples, 48);
  assert.equal(verdict("smoke", omit(48, 49)).phases.burst.lastSampleSeconds, 47);
  assert.throws(() => verdict("smoke", omit(47, 48, 49)));
  assert.throws(() => verdict("smoke", omit(0)));
  assert.throws(() => verdict("smoke", omit(15, 16)));
  assert.throws(() => verdict("smoke", omit(1, 20, 35)));
  const text = lines.join("\n");
  for (const bad of ['"poolActive":5', '"x":1', '"poolActive":-1', '"poolActive":null'])
    assert.throws(() => verdict("smoke", text.replace('"poolActive":1', bad)));
  assert.throws(() => verdict("baseline", fixture("baseline").replace(/SAMPLE \{"phase":"cooldown".*\n/, "")));
});

test("assesses p95 only with sufficient samples and qualifies the full baseline", () => {
  const slow = r => Object.assign(r.http.milliseconds.today, { p95: 501, p99: 505 });
  const small = verdict("plain", change(fixture("plain"), "burst", slow));
  assert.equal(small.phases.burst.routes.today.assessed, false);
  assert.throws(() => verdict("surge", change(fixture("surge"), "burst", slow)));
  assert.throws(() => verdict("baseline", change(fixture("baseline"), "steady", slow)));
  assert.throws(() => verdict("soak", change(fixture("soak"), "soak", r =>
    Object.assign(r.http.milliseconds["prep.edit"], { p95: 1001, p99: 1010 }))));
});

test("CLI emits one bounded line and never echoes private or malformed input on errors", t => {
  const temp = mkdtempSync(join(tmpdir(), "observation-"));
  t.after(() => rmSync(temp, { recursive: true, force: true }));
  const input = join(temp, "capture.txt");
  function run(content, revision = sha) {
    writeFileSync(input, content);
    return spawnSync(process.execPath, [fileURLToPath(new URL("observe.mjs", import.meta.url)), "smoke", input],
      { encoding: "utf8", env: { ...process.env, GITHUB_ACTIONS: "true", GITHUB_SHA: revision } });
  }
  const ok = run(fixture("smoke").replaceAll("\n", "\r\n"));
  assert.equal(ok.status, 0);
  assert.match(ok.stdout, /^OBSERVATION \{.*\}\n$/);
  assert.ok(Buffer.byteLength(ok.stdout) <= 8192);
  for (const failed of [run(fixture("smoke"), "a".repeat(40)), run(fixture("smoke"), ""),
    run("private-marker"), run(Buffer.from([255, 254, 252]))]) {
    assert.notEqual(failed.status, 0);
    assert.equal(failed.stdout, "");
    assert.doesNotMatch(failed.stderr, /private-marker|capture\.txt|Error:|stack/);
  }
});
