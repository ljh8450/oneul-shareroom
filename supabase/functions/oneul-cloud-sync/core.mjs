// Single-snapshot, authenticated V48 restore images. Never forward PG errors or row text.
import { sequences, tables } from "./layout.mjs";
const te = new TextEncoder(), td = new TextDecoder("utf-8", { fatal: true });
const bytes = (s) => te.encode(s);
const hex = (data) =>
  Array.from(new Uint8Array(data), (x) => x.toString(16).padStart(2, "0")).join(
    "",
  );
const unhex = (str) =>
  Uint8Array.from(str.match(/../g), (x) => parseInt(x, 16));
const sha = async (data) => hex(await crypto.subtle.digest("SHA-256", data));
const valid = (s) => typeof s === "string" && /^[0-9a-f]{64}$/.test(s);
const encode = (s) => bytes(JSON.stringify(s));
const from64 = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
const digestOrder = [...tables].sort(); // ASCII identifiers, same as COLLATE "C".
const overheadLimit = 96 * 1024;
const ceil = 16 * 1024 * 1024, limit = 64 * 1024 * 1024;
class Stop extends Error {}
function insist(x, code) {
  if (!x) throw new Stop(code);
}
function macKey(s) {
  insist(valid(s), "secret");
  return crypto.subtle.importKey(
    "raw",
    bytes(s),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign", "verify"],
  );
}
export async function authenticate(req, secret, now = Date.now()) {
  if (req.method !== "POST" || !valid(secret)) return null;
  const token = req.headers.get("x-oneul-mac"),
    stamp = req.headers.get("x-oneul-time");
  if (
    !valid(token) || !/^\d{10}$/.test(stamp) ||
    Math.abs(now / 1000 - Number(stamp)) > 42
  ) return null;
  const ok = await crypto.subtle.verify(
    "HMAC",
    await macKey(secret),
    unhex(token),
    bytes("oneul-cloud-v1|" + stamp),
  );
  return ok ? Number(stamp) : null;
}
async function zipped(data, unpack = false) {
  const stream = unpack
    ? new DecompressionStream("deflate")
    : new CompressionStream("deflate");
  const reader = new Blob([data]).stream().pipeThrough(stream).getReader();
  const parts = [];
  let n = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    n += value.length;
    insist(n <= limit, "size");
    parts.push(value);
  }
  return new Uint8Array(await new Blob(parts).arrayBuffer());
}
const cipher = (iv, name) => ({
  name: "AES-GCM",
  iv,
  additionalData: bytes("oneul/cloud/v1/" + name),
});
async function seal(key, name, data) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const body = await crypto.subtle.encrypt(
    cipher(iv, name),
    key,
    await zipped(data),
  );
  insist(iv.length + body.byteLength <= ceil, "part");
  const result = new Uint8Array(iv.length + body.byteLength);
  result.set(iv);
  result.set(new Uint8Array(body), 12);
  return result;
}
export async function unseal(key, name, blob) {
  const data = await crypto.subtle.decrypt(
    cipher(blob.subarray(0, 12), name),
    key,
    blob.subarray(12),
  );
  return zipped(new Uint8Array(data), true);
}
const schema = "shareroom_pilot.";
const dataSql = tables.map((t) =>
  "SELECT '" + t +
  "' n,encode(sha256(coalesce(string_agg(h,''::bytea ORDER BY h),''::bytea)),'hex') h FROM (SELECT sha256(record_send(r)) h FROM " +
  schema + t + " r) x"
).join(" UNION ALL ");
const sequenceSql = sequences.map((s) =>
  "SELECT '" + s + "' n,last_value::text v,is_called c FROM " + schema + s
).join(" UNION ALL ");
const shapeSql = `SELECT encode(sha256(convert_to(string_agg(
  jsonb_build_array(c.relname,a.attname,a.atttypid,a.atttypmod,a.attnotnull,
                    a.attidentity,a.attgenerated)::text, ',' ORDER BY c.relname COLLATE "C",a.attnum),
                    'UTF8')),'hex') shape, count(distinct c.oid)::int n
 FROM pg_class c JOIN pg_attribute a ON c.oid=a.attrelid
 WHERE c.relnamespace='shareroom_pilot'::regnamespace AND c.relkind IN ('r','p')
   AND c.relpersistence='p' AND a.attnum>0 AND NOT a.attisdropped`;
// A single compact signature on unchanged ticks. The materialized facts are read once.
// Sequences are not MVCC. Retain their observed values and always re-align before promotion.
const scan =
  `WITH d AS MATERIALIZED (${dataSql}), s AS MATERIALIZED (${sequenceSql}),
 f AS (${shapeSql}), info AS MATERIALIZED (SELECT f.shape, f.n,
 (SELECT jsonb_object_agg(n,h) FROM d) AS data,
 (SELECT jsonb_object_agg(n,jsonb_build_array(v,c)) FROM s) AS seq FROM f),
 signature AS MATERIALIZED (SELECT *,encode(sha256(convert_to(jsonb_build_array(shape,data,seq)::text,'UTF8')),'hex') AS root FROM info)
 SELECT root, (extract(epoch FROM transaction_timestamp())*1000)::bigint::text AS ms,
 CASE WHEN root IS DISTINCT FROM $1::text THEN jsonb_build_object('shape',shape,'seq',seq,
 'data',(SELECT encode(string_agg(decode(h,'hex'),''::bytea ORDER BY n COLLATE "C"),'base64') FROM d))::text END AS detail
 FROM signature WHERE n=117 AND current_user='sr_cloud_read' AND session_user=current_user
 AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname=current_user AND (rolsuper OR rolcreatedb
      OR rolcreaterole OR rolreplication OR rolbypassrls OR rolinherit OR rolconnlimit<>1))
 AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member=current_user::regrole)
 AND NOT has_schema_privilege('shareroom_pilot','CREATE')
 AND current_setting('transaction_read_only')='on'
 AND current_setting('server_version_num')::int/10000=17
 AND (SELECT bool_and(success) AND count(*) FILTER(WHERE version='48')=1 AND max(version::int)=48 FROM shareroom_pilot.flyway_schema_history)
 AND (SELECT count(*)=13 FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace AND relkind='S' AND relpersistence='p')`;
const settings = [
  "SET LOCAL search_path=pg_catalog",
  "SET LOCAL statement_timeout='10s'",
  "SET LOCAL lock_timeout='1s'",
  "SET LOCAL timezone='UTC'",
  "SET LOCAL bytea_output='hex'",
  "SET LOCAL extra_float_digits=3",
  "SET LOCAL datestyle='ISO, YMD'",
  "SET LOCAL intervalstyle='postgres'",
  "SET LOCAL row_security=off",
];
const invSql =
  `SELECT count(*)::int n,encode(sha256(convert_to(coalesce(string_agg(name||':'||encode(sha256(payload),'hex'),',' ORDER BY name COLLATE "C"),''),'UTF8')),'hex') hash,coalesce(sum(octet_length(payload)),0)::int size FROM sr_cloud.parts`;
const sum = (vals) => Object.values(vals).reduce((s, x) => s + x, 0);
const rootPin = async (key, root, hash, ms) =>
  hex(
    await crypto.subtle.sign(
      "HMAC",
      key,
      bytes("oneul-cloud-state|" + root + "|" + hash + "|" + ms),
    ),
  );
const gate =
  `SELECT root,pin,(extract(epoch FROM snapshot)*1000)::bigint::text ms,
 budget::text ceiling,extract(epoch FROM expires)::text term,
 runs::int counter, (budget-used)::int room,active,expires>clock_timestamp() fresh,last_nonce::text nonce,failures
 FROM sr_cloud.state WHERE id=1 AND current_user='sr_cloud_writer'
 AND current_user=session_user AND current_setting('server_version_num')::int/10000=17
 AND NOT has_schema_privilege('shareroom_pilot','USAGE,CREATE')
 AND NOT has_schema_privilege('sr_cipher','USAGE,CREATE')
 AND NOT has_schema_privilege('sr_cloud','CREATE')
 AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname=current_user
   AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls OR rolinherit OR rolconnlimit<>1))
 AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member=current_user::regrole)
 AND NOT has_table_privilege('sr_cloud.parts','DELETE,TRUNCATE,TRIGGER')
 AND NOT has_table_privilege('sr_cloud.state','INSERT,DELETE,TRUNCATE,TRIGGER')
 AND NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid='sr_cloud.state'::regclass
   AND attname IN ('id','budget','active','expires') AND has_column_privilege(attrelid,attnum,'UPDATE'))
 AND (SELECT count(*)=2 FROM pg_class WHERE oid IN ('sr_cloud.parts'::regclass,'sr_cloud.state'::regclass)
   AND relowner='sr_cloud_owner'::regrole AND relpersistence='p' AND relkind='r'
   AND NOT(relhasrules OR relhastriggers OR relrowsecurity OR relhassubclass))
 AND NOT EXISTS(SELECT FROM pg_trigger WHERE tgrelid IN ('sr_cloud.parts'::regclass,'sr_cloud.state'::regclass))`;
// Reserve before the remote read. A crash cannot refund the attempt or advance the watermark.
async function reserve(dest, stamp) {
  return await dest.begin(async (tx) => {
    const [state] = await tx.unsafe(gate + " FOR UPDATE NOWAIT");
    insist(
      state && state.active && state.fresh && state.failures < 5,
      "paused",
    );
    insist(Number(state.nonce) < stamp, "replay");
    const charge = state.counter ? 16384 : 8 * 1024 * 1024;
    insist(state.room >= charge, "budget");
    const updated = await tx.unsafe(
      `UPDATE sr_cloud.state SET last_nonce=$1,used=used+$2,reason='started',
      failures=failures+1 WHERE id=1 AND abs(extract(epoch FROM clock_timestamp())-$1::bigint)<=45 RETURNING id`,
      [String(stamp), charge],
    );
    insist(updated.length === 1, "clock");
    return { ...state, charge };
  });
}
async function prior(dest, state, mac) {
  const [inv] = await dest.unsafe(invSql);
  if (!state.counter) {
    insist(
      !inv.n && state.pin === null && state.ms === null && state.root === null,
      "occupied",
    );
    return inv.hash;
  }
  insist(
    inv.n === 181 && inv.size <= 2 * ceil && valid(state.root) &&
      await rootPin(mac, state.root, inv.hash, state.ms) === state.pin,
    "integrity",
  );
  return inv.hash;
}
// The root is still computed from the original JSONB. Only its wire representation
// changes. Reconstruct the complete v2 inventory before deciding what to copy.
function metadata(detail) {
  const meta = JSON.parse(detail);
  const raw = from64(meta.data);
  insist(raw.length === digestOrder.length * 32, "schema");
  meta.data = Object.fromEntries(
    digestOrder.map((
      name,
      i,
    ) => [name, hex(raw.subarray(32 * i, 32 * (i + 1)))]),
  );
  return meta;
}
async function collect(src, dest, state, aes, started, stamp, keys) {
  return src.begin("isolation level repeatable read read only", async (tx) => {
    await Promise.all(settings.map((q) => tx.unsafe(q)));
    const [s] = await tx.unsafe(scan, [state.root]);
    insist(s && valid(s.root), "source");
    insist(
      Number(s.ms) > Number(state.ms) &&
        Math.abs(Date.now() - Number(s.ms)) < 30000,
      "clock",
    );
    const changes = [];
    if (!s.detail) return { ...s, changes, transferred: 0 };
    const meta = metadata(s.detail);
    insist(
      meta.shape === keys.shape &&
        meta.data.flyway_schema_history === keys.history,
      "schema",
    );
    let old;
    // Keep the full reservation on failures. Fetch the encrypted header in
    // base64 only after the conditional debit, not as a hex bytea response.
    let overhead = 8192 + bytes(s.detail).length;
    if (state.counter) {
      const [head] = await dest.unsafe(
        `UPDATE sr_cloud.state SET used=used+$1 WHERE id=1 AND last_nonce=$2
         AND active AND expires>clock_timestamp() AND budget-used >= $1
         AND budget=$3 AND extract(epoch FROM expires)=$4::numeric
         RETURNING (SELECT encode(payload,'base64') FROM sr_cloud.parts
                    WHERE name='_head' AND octet_length(payload)<=65536) payload`,
        [overheadLimit, String(stamp), state.ceiling, state.term],
      );
      insist(head, "budget");
      insist(typeof head.payload === "string", "size");
      overhead += head.payload.length;
      old = JSON.parse(
        td.decode(await unseal(aes, "_head", from64(head.payload))),
      );
      insist(
        old.root === state.root && old.shape === meta.shape &&
          old.data.flyway_schema_history === meta.data.flyway_schema_history,
        "schema",
      );
    }
    meta.v = 2;
    meta.root = s.root;
    meta.sizes = old?.sizes || {};
    meta.parts = old?.parts || {};
    const changed = tables.filter((t) => !old || old.data[t] !== meta.data[t]);
    const ai = changed.includes("ai_jobs");
    const cap = !state.counter
      ? 6291456
      : ai
      ? 1048576
      : changed.length
      ? 262144
      : 0;
    if (state.counter && cap) {
      const step = await dest.unsafe(
        `UPDATE sr_cloud.state SET used=used+$1 WHERE id=1
        AND last_nonce=$2 AND active AND expires>clock_timestamp() AND budget-used >= $1
        AND budget=$3 AND extract(epoch FROM expires)=$4::numeric RETURNING id`,
        [cap, String(stamp), state.ceiling, state.term],
      );
      insist(step.length === 1, "budget");
    }
    // A stable UUID bucket survives deletes, input edits and row reordering.
    // The full table digest is still validated independently during replay.
    const chunksToCopy = changed.filter((t) => t !== "ai_jobs").map((t) => ({
      name: t,
      table: t,
      filter: "",
    }));
    meta.jobs = old?.jobs || {};
    if (ai) {
      overhead += 8192; // at most 64 bucket digests and their protocol envelopes
      const bucket = "get_byte(sha256(uuid_send(r.id)),0)%64";
      const buckets = await tx.unsafe(
        "SELECT b,encode(sha256(string_agg(h,''::bytea ORDER BY h)),'hex') h FROM (SELECT " +
          bucket +
          " b,sha256(record_send(r)) h FROM shareroom_pilot.ai_jobs r) d GROUP BY b",
      );
      const current = new Map(buckets.map((row) => [row.b, row.h]));
      const next = {};
      for (let i = 0; i < 64; i++) {
        const name = "ai_jobs_" + String(i).padStart(2, "0");
        const digest = current.get(i) ?? null;
        insist(digest === null || valid(digest), "table");
        next[name] = digest;
        if (!old || old.jobs[name] !== digest) {
          if (digest === null) {
            const blob = await seal(aes, name, new Uint8Array());
            meta.parts[name] = await sha(blob);
            meta.sizes[name] = 0;
            changes.push([name, blob]);
          } else {
            chunksToCopy.push({
              name,
              table: "ai_jobs",
              filter: " WHERE " + bucket + "=" + i,
            });
          }
        }
      }
      meta.jobs = next;
    }
    // Account for text escaping and NULL markers on the source before opening COPY.
    // record_out already doubles backslashes. Count controls separately and allow
    // two additional bytes per column for NULL. Keep the stream guard as well.
    if (chunksToCopy.length) {
      const estimate = chunksToCopy.map(({ table: t, filter }) =>
        "SELECT COALESCE(sum(2*octet_length(r::text)-octet_length(translate(r::text,E'\\t\\n\\r\\b\\f\\013',''))+2*(SELECT relnatts FROM pg_class WHERE oid='" +
        schema + t + "'::regclass)),0) n,count(*) k," +
        "(SELECT relnatts FROM pg_class WHERE oid='" + schema + t +
        "'::regclass) w FROM " + schema + t + " r" + filter
      ).join(" UNION ALL ");
      const [size] = await tx.unsafe(
        "SELECT sum(n)::text n,sum(1024+96*w+k*(7+4*w))::text frames FROM (" +
          estimate + ") v",
      );
      insist(Number(size.n) <= cap, "transfer");
      // Narrow multi-row tables can cost more in PostgreSQL framing than
      // their COPY body. Reject an over-reservation before fetching any rows.
      overhead += Number(size.frames);
      insist(
        !state.counter || Number(size.n) + overhead <= cap + overheadLimit,
        "transfer",
      );
    }
    let transferred = 0;
    for (const { name: t, table, filter } of chunksToCopy) {
      insist(valid(meta.data[table]), "table");
      // Read raw protocol text to avoid node:stream stalls on large COPY frames.
      // No timestamp, JSON, floating-point or 64-bit conversion through JavaScript.
      const rows = await tx.unsafe(
        "SELECT r.* FROM " + schema + table + " r" + filter,
      ).raw();
      const text = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });
      const escape = {
        "\\": "\\\\",
        "\n": "\\n",
        "\t": "\\t",
        "\r": "\\r",
        "\b": "\\b",
        "\v": "\\v",
        "\f": "\\f",
      };
      const field = (x) =>
        x === null
          ? "\\N"
          : text.decode(x).replace(/[\\\n\t\r\b\v\f]/g, (c) => escape[c]);
      const raw = bytes(
        rows.map((row) => row.map(field).join("\t") + "\n").join(""),
      );
      transferred += raw.length;
      insist(transferred <= cap, "transfer");
      const blob = await seal(aes, t, raw);
      meta.parts[t] = await sha(blob);
      meta.sizes[t] = raw.length;
      changes.push([t, blob]);
      insist(performance.now() - started < 39500, "deadline");
    }
    insist(
      !state.counter || transferred + overhead <= cap + overheadLimit,
      "transfer",
    );
    insist(
      sum(meta.sizes) <= limit && Object.keys(meta.parts).length === 180,
      "size",
    );
    changes.push(["_head", await seal(aes, "_head", encode(meta))]);
    const expected = { ...meta.parts, _head: await sha(changes.at(-1)[1]) };
    const inventory = await sha(
      bytes(
        Object.keys(expected).sort().map((n) => n + ":" + expected[n]).join(
          ",",
        ),
      ),
    );
    return {
      ...s,
      changes,
      transferred,
      inventory,
      cap,
      overhead: ai || changed.length > 4 || transferred > 16384
        ? Math.max(overheadLimit, overhead)
        : overhead,
      changedTables: changed.length,
    };
  });
}
async function write(dest, state, oldHash, now, stamp, mac, started) {
  return dest.begin(async (tx) => {
    const [s] = await tx.unsafe(gate + " FOR UPDATE NOWAIT");
    insist(
      s?.active && s.fresh && Number(s.nonce) === stamp &&
        s.pin === state.pin && s.root === state.root &&
        s.ceiling === state.ceiling && s.term === state.term,
      "superseded",
    );
    const [before] = await tx.unsafe(invSql);
    insist(before.hash === oldHash, "conflict");
    for (let i = 0; i < now.changes.length; i += 12) {
      const args = now.changes.slice(i, i + 12);
      const values = args.map((_, j) =>
        "($" + (2 * j + 1) + ",$" + (2 * j + 2) + "::bytea)"
      ).join(",");
      const rows = await tx.unsafe(
        "INSERT INTO sr_cloud.parts(name,payload) VALUES " + values +
          " ON CONFLICT(name) DO UPDATE SET payload=excluded.payload RETURNING name,encode(sha256(payload),'hex') h",
        args.flatMap(([n, b]) => [n, b]),
      );
      insist(rows.length === args.length, "partial");
      for (const [n, b] of args) {
        insist(rows.find((r) => r.name === n)?.h === await sha(b), "partial");
      }
    }
    const inv = now.changes.length ? (await tx.unsafe(invSql))[0] : before;
    insist(inv.n === 181 && inv.size <= 2 * ceil, "size");
    insist(inv.hash === (now.inventory ?? oldHash), "conflict");
    const pin = await rootPin(mac, now.root, inv.hash, now.ms);
    const refund = state.counter && now.changes.length
      ? now.cap - now.transferred + overheadLimit - now.overhead
      : 0;
    insist(performance.now() - started < 45000, "deadline");
    const ok = await tx.unsafe(
      `UPDATE sr_cloud.state SET used=used-$1, root=$2,pin=$3,
      prior_age_ms=(extract(epoch from (clock_timestamp()-snapshot))*1000)::bigint,
      snapshot=to_timestamp($4::bigint/1000.0), last_ok=clock_timestamp(), reason='ok',
      runs=runs+1,changed=$5,failures=0 WHERE id=1 AND active AND expires>clock_timestamp()
      AND clock_timestamp()-to_timestamp($4::bigint/1000.0) BETWEEN interval '-5 seconds' AND interval '60 seconds'
      RETURNING runs,changed`,
      [refund, now.root, pin, now.ms, now.changedTables ?? 0],
    );
    insist(ok.length === 1, "expired");
    return ok[0];
  });
}
export async function capture(src, dest, stamp, keys) {
  const started = performance.now();
  insist(
    valid(keys.encryption) && valid(keys.pin) && keys.encryption !== keys.pin,
    "secret",
  );
  const aes = await crypto.subtle.importKey(
    "raw",
    unhex(keys.encryption),
    "AES-GCM",
    false,
    ["encrypt", "decrypt"],
  );
  // Bind the AES key as well, even when the source has no changed tables.
  const mac = await macKey(
    hex(
      await crypto.subtle.sign(
        "HMAC",
        await macKey(keys.pin),
        unhex(keys.encryption),
      ),
    ),
  );
  const state = await reserve(dest, stamp);
  try {
    const oldHash = await prior(dest, state, mac);
    const now = await collect(src, dest, state, aes, started, stamp, keys);
    return await write(dest, state, oldHash, now, stamp, mac, started);
  } catch (e) {
    const category = e instanceof Stop ? e.message : "transport";
    await dest.unsafe(
      "UPDATE sr_cloud.state SET reason=$1 WHERE id=1 AND last_nonce=$2 AND reason='started'",
      [category, String(stamp)],
    ).catch(() => {});
    throw e;
  }
}
export function client(pg, cfg, source) {
  const ref = source ? cfg.a : cfg.b,
    name = source ? "sr_cloud_read" : "sr_cloud_writer";
  const host = source ? cfg.ah : cfg.bh, password = source ? cfg.ap : cfg.bp;
  const region = source ? "ap-southeast-1" : "ap-northeast-2";
  insist(
    cfg.a !== cfg.b && /^[a-z]{20}$/.test(ref) &&
      new RegExp("^aws-[0-9]+-" + region + "[.]pooler[.]supabase[.]com$").test(
        host,
      ) &&
      valid(password),
    "endpoint",
  );
  return pg({
    host,
    port: 5432,
    user: name + "." + ref,
    password,
    database: "postgres",
    ssl: { servername: host, rejectUnauthorized: true },
    max: 1,
    fetch_types: false,
    prepare: false,
    connect_timeout: 7,
    idle_timeout: 60,
    onnotice: () => {},
    connection: { application_name: "oneul-cloud-v1" },
  });
}
