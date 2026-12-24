import { captureAndReport } from "../../supabase/functions/oneul-cloud-sync/monitor.mjs";

function check(value) {
  if (!value) throw new Error("monitor assertion");
}
const ids = [crypto.randomUUID(), crypto.randomUUID()];
const setting = () => ids.join(",");
const result = { runs: 1, changed: 0 };
const commit = async () => result;

Deno.test("no external request before commit or with an invalid pair", async () => {
  let called = 0;
  const send = () => {
    called++;
    throw new Error();
  };
  for (
    const value of [
      undefined,
      "",
      ids[0],
      ids.join("/") + "?q",
      ids.join(",") + "\n",
      ids[0] + "," + ids[0],
      "https://example.com," + ids[1],
      setting() + "," + ids[0],
    ]
  ) {
    const receipt = await captureAndReport(commit, () => value, send);
    check(
      receipt.result === result &&
        receipt.status === (value ? "invalid" : "disabled"),
    );
  }
  const refused = new Error("failed transaction");
  let observed;
  try {
    await captureAndReport(() => Promise.reject(refused), setting, send);
  } catch (error) {
    observed = error;
  }
  check(observed === refused && called === 0);
});

Deno.test("two empty POSTs after commit and no retry on ambiguous responses", async () => {
  for (
    const [status, body] of [
      [200, "OK\n"],
      [200, "not found"],
      [200, "rate limited"],
      [301, "OK"],
      [503, "OK"],
      [0, "failure"],
    ]
  ) {
    const seen = [];
    let committed = 0;
    const receipt = await captureAndReport(
      async () => {
        await Promise.resolve();
        committed++;
        return result;
      },
      setting,
      (url, opts) => {
        seen.push({ url, opts, committed });
        if (status === 0) throw new Error(url);
        return new Response(body, { status });
      },
    );
    check(receipt.result === result && committed === 1 && seen.length === 2);
    check(
      receipt.status ===
        (status === 200 && body.trim() === "OK" ? "ok" : "unconfirmed"),
    );
    seen.forEach(({ url, opts, committed }, i) => {
      check(committed === 1 && url === "https://hc-ping.com/" + ids[i]);
      check(!opts.headers && !opts.body && opts.signal instanceof AbortSignal);
      check(
        opts.redirect === "error" && opts.method === "POST" &&
          opts.credentials === "omit" && opts.referrerPolicy === "no-referrer",
      );
    });
  }
});

Deno.test("synthetic external clock signals one outage and one recovery per severity", async () => {
  let now = 0;
  const times = new Map(), events = [], down = new Set();
  const send = (url) => {
    const id = ids.indexOf(url.split("/").pop());
    times.set(id, now);
    if (down.delete(id)) events.push([now, id, "up"]);
    return new Response("OK");
  };
  // OnCalendar at :30 UTC plus 3 minutes. Urgent stays relative to
  // the last successful signal, with a 1-minute period and 3-minute grace.
  const warningAt = (last) => (Math.floor((last - 30) / 60) + 1) * 60 + 210;
  check(warningAt(2) === 210 && warningAt(29) === 210 && warningAt(31) === 270);
  const tick = () => {
    for (const [id, last] of times) {
      if (now >= [warningAt(last), last + 240][id] && !down.has(id)) {
        down.add(id);
        events.push([now, id, "down"]);
      }
    }
  };
  await captureAndReport(commit, setting, send);
  // Two planned waits send no heartbeat. A real save at minute 3 is safe.
  for (now of [60, 120, 179, 180]) tick();
  check(events.length === 0);
  now = 180;
  await captureAndReport(commit, setting, send);
  // Neither a lost network response nor a failed commit resets the remote timer.
  for (now of [240, 300, 360, 389, 390, 391, 419, 420, 421, 480]) {
    await captureAndReport(commit, setting, () => Promise.reject(new Error()));
    tick();
  }
  now = 495;
  await captureAndReport(commit, setting, send);
  now = 555;
  await captureAndReport(commit, setting, send);
  check(
    JSON.stringify(events) ===
      JSON.stringify([[390, 0, "down"], [420, 1, "down"], [495, 0, "up"], [
        495,
        1,
        "up",
      ]]),
  );
});
