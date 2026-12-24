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
  const tick = () => {
    for (const [id, last] of times) {
      if (now - last >= [120, 240][id] && !down.has(id)) {
        down.add(id);
        events.push([now, id, "down"]);
      }
    }
  };
  await captureAndReport(commit, setting, send);
  now = 60;
  await captureAndReport(commit, setting, send);
  // Neither a lost network response nor a failed commit resets the remote timer.
  for (now of [120, 179, 180, 181, 240, 299, 300, 301, 360]) {
    await captureAndReport(commit, setting, () => Promise.reject(new Error()));
    tick();
  }
  now = 375;
  await captureAndReport(commit, setting, send);
  now = 435;
  await captureAndReport(commit, setting, send);
  check(
    JSON.stringify(events) ===
      JSON.stringify([[180, 0, "down"], [300, 1, "down"], [375, 0, "up"], [
        375,
        1,
        "up",
      ]]),
  );
});
