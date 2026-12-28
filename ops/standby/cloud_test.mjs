// Isolated test process. The caller passes ephemeral SCRAM passwords over stdin only.
import postgres from "npm:postgres@3.4.8";
import {
  authenticate,
  capture,
  client,
} from "../../supabase/functions/oneul-cloud-sync/core.mjs";
import {
  bookTables,
  goalTables,
  sequences,
  studyTables,
  tables,
} from "../../supabase/functions/oneul-cloud-sync/layout.mjs";
const obj = JSON.parse(await new Response(Deno.stdin.readable).text());
function create(p, user) {
  if (!["cloud_a", "offline_trial"].includes(p.database)) {
    throw new Error("target");
  }
  return postgres({
    host: "127.0.0.1",
    port: p.port,
    user,
    password: p.password,
    database: p.database,
    ssl: false,
    connect_timeout: 4,
    max: 1,
    fetch_types: false,
    prepare: false,
    onnotice: () => {},
  });
}
function eq(a, b) {
  if (a !== b) throw new Error("unexpected");
}
const a = create(obj.source, "sr_cloud_read"),
  b = create(obj.target, "sr_cloud_writer");
try {
  eq(
    JSON.stringify(
      obj.schema === 52
        ? goalTables
        : obj.schema === 51
        ? bookTables
        : obj.schema === 50
        ? studyTables
        : tables,
    ),
    JSON.stringify(obj.tables),
  );
  eq(JSON.stringify(sequences), JSON.stringify(obj.sequences));
  const stamp = obj.stamp;
  const fake = (sig, ts = stamp) =>
    new Request("https://test.invalid/", {
      method: "POST",
      headers: { "x-oneul-time": String(ts), "x-oneul-mac": sig },
    });
  eq(await authenticate(fake(obj.mac), obj.secret, stamp * 1000), stamp);
  eq(await authenticate(fake(obj.mac), obj.secret, (stamp + 43) * 1000), null);
  eq(await authenticate(fake("0".repeat(64)), obj.secret, stamp * 1000), null);
  eq(
    await authenticate(fake(obj.mac, stamp - 1), obj.secret, stamp * 1000),
    null,
  );
  try {
    client(postgres, {
      a: "a".repeat(20),
      b: "b".repeat(20),
      ah: "example.com",
      ap: obj.secret,
    }, true);
    throw new Error("accepted");
  } catch (e) {
    eq(e.message, "endpoint");
  }
  // Keep the actual DB gate. Simulate an old reservation surviving renewal by
  // substituting the previous window in the returned client-side receipt.
  const destination = obj.previousWindow
    ? {
      unsafe: (...args) => b.unsafe(...args),
      async begin(fn) {
        const result = await b.begin(fn);
        if (Object.hasOwn(result, "charge")) {
          result.term = "1";
        }
        return result;
      },
    }
    : b;
  const { runs, changed } = await capture(a, destination, stamp, obj.keys, {
    packRows: obj.noRows !== true,
  });
  console.log(JSON.stringify({ runs: Number(runs), changed }));
} catch (e) {
  const allowed = [
    "source",
    "clock",
    "table",
    "secret",
    "size",
    "endpoint",
    "schema",
    "transport",
    "transfer",
    "replay",
    "deadline",
    "superseded",
    "conflict",
    "expired",
    "partial",
    "occupied",
    "paused",
    "budget",
    "integrity",
    "unexpected",
  ];
  console.log(
    JSON.stringify({
      error: allowed.includes(e.message) ? e.message : "driver",
      code: /^[A-Z0-9]{5}$/.test(e.code) ? e.code : undefined,
      frame: [
        ...(String(e.stack).matchAll(
          /(core.mjs|cloud_test.mjs|connection.js|index.js):(\d+):/g,
        )),
      ].slice(0, 4).map((x) => x[1] + "-" + x[2]),
    }),
  );
} finally {
  await Promise.allSettled([a.end({ timeout: 1 }), b.end({ timeout: 1 })]);
}
