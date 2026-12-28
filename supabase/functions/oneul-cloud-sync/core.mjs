// Each chain pins one source schema. Never forward PG errors or row text.
import {
  bookTables,
  goalTables,
  sequences,
  studyTables,
  tables as legacyTables,
} from "./layout.mjs";
import { filePatch, fileTables } from "./file-bodies.mjs";
import {
  maxEncrypted,
  maxPlain,
  maxSlots,
  segmentPatch,
  series,
  studyTable,
} from "./segments.mjs";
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
const overheadLimit = 96 * 1024;
const ceil = 16 * 1024 * 1024, limit = 64 * 1024 * 1024;
class Stop extends Error {}
function insist(x, code) {
  if (!x) throw new Stop(code);
}
// An operator can pin the new layout without exporting or replacing login keys.
function pinSchema(cfg, pins, schema) {
  if (pins === undefined) return cfg;
  insist(typeof pins === "string" && pins.length === 129, "schema");
  const [shape, history] = pins.split(".");
  insist(valid(shape) && valid(history), "schema");
  insist(
    (schema === 49 && (cfg.schema === undefined || cfg.schema === 48)) ||
      (schema === 50 && cfg.schema === 49) ||
      (schema === 51 && cfg.schema === 50) ||
      (schema === 52 && cfg.schema === 51) ||
      (cfg.schema === schema && cfg.shape === shape && cfg.history === history),
    "schema",
  );
  return { ...cfg, schema, shape, history };
}
export function schemaConfig(cfg, pins49, pins50, pins51, pins52) {
  const study = pinSchema(pinSchema(cfg, pins49, 49), pins50, 50);
  return pinSchema(pinSchema(study, pins51, 51), pins52, 52);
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
const dataSql = (tables) =>
  tables.map((t) =>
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
const scan = (tables) =>
  `WITH d AS MATERIALIZED (${
    dataSql(tables)
  }), s AS MATERIALIZED (${sequenceSql}),
 f AS (${shapeSql}), info AS MATERIALIZED (SELECT f.shape, f.n,
 (SELECT jsonb_object_agg(n,h) FROM d) AS data,
 (SELECT jsonb_object_agg(n,jsonb_build_array(v,c)) FROM s) AS seq FROM f),
 signature AS MATERIALIZED (SELECT *,encode(sha256(convert_to(jsonb_build_array(shape,data,seq)::text,'UTF8')),'hex') AS root FROM info)
 SELECT root, (extract(epoch FROM transaction_timestamp())*1000)::bigint::text AS ms,
 CASE WHEN root IS DISTINCT FROM $1::text THEN jsonb_build_object('shape',shape,'seq',seq,
 'data',(SELECT encode(string_agg(decode(h,'hex'),''::bytea ORDER BY n COLLATE "C"),'base64') FROM d))::text END AS detail
 FROM signature WHERE n=${tables.length} AND current_user='sr_cloud_read' AND session_user=current_user
 AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname=current_user AND (rolsuper OR rolcreatedb
      OR rolcreaterole OR rolreplication OR rolbypassrls OR rolinherit OR rolconnlimit<>1))
 AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member=current_user::regrole)
 AND NOT has_schema_privilege('shareroom_pilot','CREATE')
 AND current_setting('transaction_read_only')='on'
 AND current_setting('server_version_num')::int/10000=17
 AND (SELECT bool_and(success) AND count(*) FILTER(WHERE version=$2::int::text)=1
      AND max(version::int)=$2::int FROM shareroom_pilot.flyway_schema_history)
 AND (SELECT count(*)=CASE WHEN $2::int IN (49,50,51,52) THEN 2 ELSE 0 END FROM pg_attribute
      WHERE attrelid='shareroom_pilot.file_assets'::regclass AND NOT attisdropped
        AND attname IN ('preparation_id','goal_id') AND atttypid='uuid'::regtype)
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
async function prior(dest, state, mac, segments, base) {
  const [inv] = await dest.unsafe(invSql);
  if (!state.counter) {
    insist(
      !inv.n && state.pin === null && state.ms === null && state.root === null,
      "occupied",
    );
    return inv.hash;
  }
  insist(
    inv.n >= base && inv.n <= base + (segments ? maxSlots : 0) &&
      inv.size <= (segments && inv.n > base ? maxEncrypted : 2 * ceil) &&
      valid(state.root) &&
      await rootPin(mac, state.root, inv.hash, state.ms) === state.pin,
    "integrity",
  );
  return inv.hash;
}
// The root is still computed from the original JSONB. Only its wire representation
// changes. Reconstruct the complete v2 inventory before deciding what to copy.
function metadata(detail, tables) {
  const digestOrder = [...tables].sort(); // ASCII identifiers, same as COLLATE "C".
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
// V3 keeps the V2 inventory names. One table holds 32 logical buckets,
// each an encrypted directory followed by independently sealed COPY rows.
// A row update removes its old fingerprint and inserts the new one. Identical
// rows are a multiset. B never receives plaintext fingerprints or row keys.
const rowHash = "sha256(record_send(r))";
const rowGroups = 32;
const emptyGroups = () => Array(rowGroups).fill(null);
const framePlan = (table, filter) =>
  "SELECT COALESCE(sum(2*octet_length(r::text)-octet_length(translate(r::text,E'\\t\\n\\r\\b\\f\\013',''))+2*(SELECT relnatts FROM pg_class WHERE oid='" +
  schema + table + "'::regclass)),0) n,count(*) k," +
  "(SELECT relnatts FROM pg_class WHERE oid='" + schema + table +
  "'::regclass) w FROM " + schema + table + " r" + filter;

function copyRow(row) {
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
  return row.map((x) =>
    x === null
      ? "\\N"
      : text.decode(x).replace(/[\\\n\t\r\b\v\f]/g, (c) => escape[c])
  ).join("\t") + "\n";
}

// Reserve space for the complete result of a query before opening its stream.
function meter(state, cap, overhead) {
  let used = 0;
  function check(extra = 0) {
    insist(
      !state.counter || overhead + used + extra <= cap + overheadLimit,
      "transfer",
    );
  }
  return {
    // Account for promotion separately. Other tables still share the usual
    // copy ceiling even when the study conversion reserved extra bytes.
    finishPromotion() {
      cap = Math.min(cap, used + 262144);
    },
    reserve(n) {
      check(n);
    },
    add(n) {
      overhead += n;
      check();
    },
    plan(n, frames) {
      insist(used + n <= cap, "transfer");
      overhead += frames;
      check(n);
    },
    copy(n) {
      used += n;
      insist(used <= cap, "transfer");
      check();
    },
    finish() {
      check();
      return { transferred: used, overhead };
    },
  };
}

async function rowPatch(tx, dest, aes, meta, name, count, costs, started) {
  const prior = meta.rows[name] ?? emptyGroups();
  insist(prior.length === rowGroups && count <= 4096, "transfer");
  // Return row hashes for changed groups only. Never send identifiers,
  // cursors or plaintext back to A. The table is from the pinned layout.
  const current = await tx.unsafe(
    "WITH hashes AS MATERIALIZED (SELECT " + rowHash + " h FROM " + schema +
      name + " r), " +
      "buckets AS (SELECT get_byte(h,0)%32 b,string_agg(h,''::bytea ORDER BY h) list FROM hashes GROUP BY 1) " +
      "SELECT b,encode(sha256(list),'hex') digest,octet_length(list)/32 AS n FROM buckets",
  );
  const next = emptyGroups(), touched = [], indexes = [], fresh = new Set();
  costs.add(1024 + current.length * 96);
  const active = new Map(current.map((r) => [r.b, r]));
  let at = 0, queryBytes = 0;
  const buckets = prior.map((prev, i) => {
    const offset = at;
    at += prev?.[3] ?? 0;
    const group = active.get(i);
    if (group) {
      insist(group.n > 0 && group.n <= 1024 && valid(group.digest), "transfer");
    }
    const keep = !!group && group.digest === prev?.[0];
    if (group && !keep) {
      touched.push(i);
      queryBytes += group.n * 45 + 64;
      if (prev) {
        indexes.push([i, offset + 1, prev[2]]);
        queryBytes += Math.ceil(prev[2] * 1.37) + 64;
      }
    }
    return { prev, group, offset, keep, rows: [], old: new Map() };
  });
  if (touched.length) {
    costs.add(queryBytes + 1024);
    const lists = await tx.unsafe(
      "WITH hashes AS MATERIALIZED (SELECT " + rowHash + " h FROM " + schema +
        name + " r) " +
        "SELECT get_byte(h,0)%32 b,encode(string_agg(h,''::bytea ORDER BY h),'base64') list FROM hashes " +
        "WHERE get_byte(h,0)%32=ANY(string_to_array($1,',')::int[]) GROUP BY 1",
      [touched.join(",")],
    );
    insist(lists.length === touched.length, "table");
    if (indexes.length) {
      const old = await dest.unsafe(
        "SELECT (x->>0)::int b,encode(substring(payload FROM (x->>1)::int FOR (x->>2)::int),'base64') data " +
          "FROM sr_cloud.parts CROSS JOIN jsonb_array_elements($2::text::jsonb) x WHERE name=$1",
        [name, JSON.stringify(indexes)],
      );
      insist(old.length === indexes.length, "integrity");
      for (const { b, data } of old) {
        const part = buckets[b];
        const entries = JSON.parse(
          td.decode(await unseal(aes, name + ":index:" + b, from64(data))),
        );
        let start = part.offset + part.prev[2];
        for (const [h, n, k] of entries) {
          insist(
            valid(h) && Number.isSafeInteger(n) && n > 0 &&
              Number.isSafeInteger(k) && k >= 28,
            "integrity",
          );
          if (!part.old.has(h)) part.old.set(h, []);
          part.old.get(h).push({ start, n, k });
          start += k;
        }
        insist(start === part.offset + part.prev[3], "integrity");
      }
    }
    for (const { b, list } of lists) {
      const raw = from64(list), part = buckets[b];
      insist(
        raw.length === 32 * part.group.n &&
          await sha(raw) === part.group.digest,
        "table",
      );
      for (let i = 0; i < raw.length; i += 32) {
        const h = hex(raw.subarray(i, i + 32));
        const old = part.old.get(h)?.pop();
        part.rows.push({ h, old });
        if (!old) fresh.add(h);
      }
    }
  }
  const incoming = new Map();
  if (fresh.size) {
    const filter = " WHERE encode(" + rowHash +
      ",'hex')=ANY(string_to_array($1,','))";
    const args = [[...fresh].join(",")];
    const [size] = await tx.unsafe(framePlan(name, filter), args);
    costs.plan(
      Number(size.n),
      1024 + 96 * size.w + Number(size.k) * (75 + 4 * size.w),
    );
    const rows = await tx.unsafe(
      "SELECT encode(" + rowHash + ",'hex'),r.* FROM " + schema + name + " r" +
        filter,
      args,
    ).raw();
    for (const [id, ...fields] of rows) {
      const h = td.decode(id), raw = bytes(copyRow(fields));
      costs.copy(raw.length);
      insist(fresh.has(h), "table");
      if (!incoming.has(h)) incoming.set(h, []);
      incoming.get(h).push(raw);
    }
  }
  // Positive offsets refer to the locked prior ciphertext, negative ones to
  // new ciphertext. Coalesce consecutive old ranges for a bounded SQL plan.
  const slices = [], blobs = [];
  let inserted = 0, total = 0, plain = 0;
  const reuse = (start, k) => {
    const tail = slices.at(-1);
    if (tail && tail[0] > 0 && tail[0] + tail[1] === start + 1) tail[1] += k;
    else slices.push([start + 1, k]);
    total += k;
  };
  const append = (blob) => {
    slices.push([-1 - inserted, blob.length]);
    blobs.push(blob);
    inserted += blob.length;
    total += blob.length;
  };
  for (const [i, part] of buckets.entries()) {
    if (!part.group) continue;
    if (part.keep) {
      next[i] = part.prev;
      plain += part.prev[1];
      reuse(part.offset, part.prev[3]);
      continue;
    }
    const entries = [], pieces = [];
    let clear = 0;
    for (const { h, old } of part.rows) {
      if (old) {
        entries.push([h, old.n, old.k]);
        pieces.push(old);
        clear += old.n;
      } else {
        const raw = incoming.get(h)?.pop();
        insist(raw, "table");
        const blob = await seal(aes, name + ":row:" + h, raw);
        entries.push([h, raw.length, blob.length]);
        pieces.push(blob);
        clear += raw.length;
      }
    }
    insist(
      entries.length === part.group.n && performance.now() - started < 39500,
      "deadline",
    );
    const index = await seal(aes, name + ":index:" + i, encode(entries));
    const start = total;
    append(index);
    for (const p of pieces) {
      p instanceof Uint8Array ? append(p) : reuse(p.start, p.k);
    }
    next[i] = [part.group.digest, clear, index.length, total - start];
    plain += clear;
  }
  if (!count) append(await seal(aes, name, new Uint8Array()));
  insist(total > 0 && total <= ceil && plain <= limit, "size");
  meta.rows[name] = next;
  meta.sizes[name] = plain;
  const added = new Uint8Array(await new Blob(blobs).arrayBuffer());
  return rebuild(meta, name, added, slices, total);
}

function rebuild(meta, name, added, slices, total) {
  return async (writer) => {
    // Reconstruct entirely inside B. This is executed under the same state
    // lock and preimage check as the regular parts, before signing the head.
    const [saved] = await writer.unsafe(
      "UPDATE sr_cloud.parts p SET payload=(SELECT string_agg(substring(" +
        "CASE WHEN (x->>0)::int>0 THEN p.payload ELSE $2::bytea END FROM abs((x->>0)::int) FOR (x->>1)::int)," +
        "''::bytea ORDER BY ord) FROM jsonb_array_elements($3::text::jsonb) WITH ORDINALITY a(x,ord)) " +
        "WHERE p.name=$1 AND encode(sha256(p.payload),'hex')=$4 " +
        "RETURNING octet_length(payload) n,encode(sha256(payload),'hex') h",
      [name, added, JSON.stringify(slices), meta.parts[name]],
    );
    insist(saved?.n === total && valid(saved.h), "partial");
    meta.parts[name] = saved.h;
  };
}

async function collect(
  src,
  dest,
  state,
  aes,
  started,
  stamp,
  keys,
  packRows,
  tables,
) {
  const schemaVersion = keys.schema === undefined ? 48 : keys.schema;
  const segments = keys.segments === true;
  const files = segments && packRows && keys.fileBodies === true;
  return src.begin("isolation level repeatable read read only", async (tx) => {
    await Promise.all(settings.map((q) => tx.unsafe(q)));
    // Even a no-change tick must honor the operator's V50+ pins. The compact
    // response omits the full metadata when the signed root is unchanged.
    const [s] = schemaVersion >= 50
      ? await tx.unsafe(
        scan(tables) + " AND shape=$3 AND data->>'flyway_schema_history'=$4",
        [state.root, schemaVersion, keys.shape, keys.history],
      )
      : await tx.unsafe(scan(tables), [state.root, schemaVersion]);
    insist(s && valid(s.root), "source");
    insist(
      Number(s.ms) > Number(state.ms) &&
        Math.abs(Date.now() - Number(s.ms)) < 30000,
      "clock",
    );
    const changes = [];
    if (!s.detail) return { ...s, changes, transferred: 0, segments };
    const meta = metadata(s.detail, tables);
    if (schemaVersion !== 48) meta.schema = schemaVersion;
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
        old.schema === meta.schema && old.root === state.root &&
          old.shape === meta.shape &&
          old.data.flyway_schema_history === meta.data.flyway_schema_history,
        "schema",
      );
    }
    insist(
      !old || (old.v === 2 && !old.rows && !old.segments && !old.files) ||
        (old.v === 3 && old.rows && !old.segments && !old.files) ||
        (segments && old.v === 4 && old.segments && !old.files) ||
        (files && old.v === 5 && old.segments && old.files),
      "integrity",
    );
    meta.v = old?.v ?? 2;
    if (old?.rows) meta.rows = old.rows;
    if (old?.segments) meta.segments = old.segments;
    if (old?.files) meta.files = old.files;
    meta.root = s.root;
    meta.sizes = old?.sizes || {};
    meta.parts = old?.parts || {};
    const changed = tables.filter((t) => !old || old.data[t] !== meta.data[t]);
    const ai = changed.includes("ai_jobs");
    const splitStudy = segments && schemaVersion >= 51;
    // A legacy snapshot can already contain 4096 packed rows. Reserve the
    // larger existing 1 MiB allowance only to convert that table, never as
    // an ongoing increase to the regular 256 KiB transfer ceiling.
    const promotingStudy = !ai && splitStudy && changed.includes(studyTable) &&
      !old?.segments?.[studyTable] && old?.sizes[studyTable] >= 131072;
    const cap = !state.counter
      ? 6291456
      : ai || promotingStudy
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
    const streams = changed.filter((t) =>
      segments && (series.has(t) || (splitStudy && t === studyTable))
    );
    const chunksToCopy = changed.filter((t) =>
      t !== "ai_jobs" && !streams.includes(t)
    ).map((t) => ({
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
    const costs = meter(state, cap, overhead), patches = [];
    const helpers = {
      insist,
      valid,
      sha,
      seal,
      unseal,
      decode: (data) => JSON.parse(td.decode(data)),
      encode,
      from64,
      bytes,
      hex,
      copyRow,
      framePlan,
      rebuild,
    };
    // Convert study history first, limiting the rest of the transaction to
    // a normal delta. The final debit still uses the original reservation.
    if (promotingStudy) {
      streams.splice(streams.indexOf(studyTable), 1);
      streams.unshift(studyTable);
    }
    for (const table of streams) {
      meta.segments ??= {};
      await segmentPatch({
        tx,
        dest,
        meta,
        aes,
        started,
        costs,
        changes,
        patches,
        helpers,
      }, table);
      if (promotingStudy && table === studyTable) costs.finishPromotion();
    }
    // The two file tables share one allowance across V5, V3 and ordinary
    // COPY. Never borrow from a simultaneous AI job's larger reservation.
    const fileCap = state.counter ? 262144 : cap;
    let fileBytes = 0;
    const checkFiles = (n) => insist(fileBytes + n <= fileCap, "transfer");
    const fileCosts = {
      add: costs.add,
      plan(n, frames) {
        checkFiles(n);
        costs.plan(n, frames);
      },
      copy(n) {
        checkFiles(n);
        fileBytes += n;
        costs.copy(n);
      },
    };
    const limited = (table) =>
      keys.fileBodies === true && fileTables.includes(table);
    const costFor = (table) => limited(table) ? fileCosts : costs;
    // Promote only on a changed file table, after V4 has been established.
    // Unconverted tables, including existing V3 packs, retain their formats.
    if (files && meta.segments) {
      for (const name of fileTables) {
        const i = chunksToCopy.findIndex((chunk) => chunk.name === name);
        if (i < 0) continue;
        const handled = await filePatch({
          schema: schemaVersion,
          tx,
          dest,
          meta,
          aes,
          started,
          costs: fileCosts,
          changes,
          patches,
          helpers,
        }, name);
        if (handled) chunksToCopy.splice(i, 1);
      }
    }
    if (chunksToCopy.length) {
      const estimate = chunksToCopy.map(({ table, filter }, i) =>
        "SELECT " + i + " idx,v.* FROM (" + framePlan(table, filter) + ") v"
      ).join(" UNION ALL ");
      const sizes = await tx.unsafe(estimate);
      insist(sizes.length === chunksToCopy.length, "table");
      // Process existing V3 patches first. A large packed table can have
      // a tiny delta, so never reserve its entire source size again.
      let scanned = 0, frames = 0, rawFiles = 0;
      const candidates = [];
      for (const { idx, n, k, w } of sizes) {
        const chunk = chunksToCopy[idx];
        const count = Number(k);
        // Keep packed tables through their last deletion. If one grows
        // beyond the directory bound, try the original whole-table path
        // under its normal reservation. A failed copy leaves V3 untouched.
        if (
          meta.rows?.[chunk.name] && count <= 4096
        ) {
          meta.v = 3;
          meta.rows ??= {};
          patches.push(
            await rowPatch(
              tx,
              dest,
              aes,
              meta,
              chunk.name,
              count,
              costFor(chunk.table),
              started,
            ),
          );
          chunk.packed = true;
        } else {
          if (meta.rows?.[chunk.name]) {
            delete meta.rows[chunk.name];
            if (!Object.keys(meta.rows).length) {
              delete meta.rows;
              meta.v = 2;
            }
          }
          const framing = 1024 + 96 * w + count * (7 + 4 * w);
          scanned += Number(n);
          if (limited(chunk.table)) rawFiles += Number(n);
          frames += framing;
          if (
            state.counter && packRows && chunk.table !== "ai_jobs" &&
            Number(n) >= 65536 && count > 1 && count <= 4096
          ) {
            candidates.push({ chunk, count, n: Number(n), framing });
          }
        }
      }
      // The first conversion fetches every row. Bound its extra hash
      // lists, result columns and protocol envelopes across ALL tables
      // before initiating any optional conversion. A narrow dense table
      // that fits V2 must not fail just because we tried to partition it.
      const settled = costs.finish();
      let spare = cap + overheadLimit - settled.overhead - settled.transferred -
        scanned - frames;
      for (const { chunk, count, n, framing } of candidates) {
        const extra = 2048 + rowGroups * (96 + 64) + count * (45 + 68);
        if (extra > spare) continue;
        spare -= extra;
        scanned -= n;
        if (limited(chunk.table)) rawFiles -= n;
        frames -= framing;
        meta.v = 3;
        meta.rows ??= {};
        patches.push(
          await rowPatch(
            tx,
            dest,
            aes,
            meta,
            chunk.name,
            count,
            costFor(chunk.table),
            started,
          ),
        );
        chunk.packed = true;
      }
      checkFiles(rawFiles);
      costs.plan(scanned, frames);
    }
    for (const { name: t, table, filter, packed } of chunksToCopy) {
      if (packed) continue;
      insist(valid(meta.data[table]), "table");
      const rows = await tx.unsafe(
        "SELECT r.* FROM " + schema + table + " r" + filter,
      ).raw();
      const raw = bytes(rows.map(copyRow).join(""));
      costFor(table).copy(raw.length);
      const blob = await seal(aes, t, raw);
      meta.parts[t] = await sha(blob);
      meta.sizes[t] = raw.length;
      changes.push([t, blob]);
      insist(performance.now() - started < 39500, "deadline");
    }
    const { transferred, overhead: charged } = costs.finish();
    if (meta.segments) {
      meta.v = meta.files ? 5 : 4;
      if (meta.rows && !Object.keys(meta.rows).length) delete meta.rows;
    }
    insist(
      sum(meta.sizes) <= (meta.segments ? maxPlain : limit) &&
        Object.keys(meta.sizes).length >= tables.length + 63 &&
        Object.keys(meta.sizes).length <=
          tables.length + 63 + (meta.segments ? maxSlots : 0),
      "size",
    );
    async function finish(writer) {
      for (const patch of patches) await patch(writer);
      insist(
        Object.keys(meta.parts).length === Object.keys(meta.sizes).length,
        "size",
      );
      const head = await seal(aes, "_head", encode(meta));
      insist(head.length <= 65536, "size");
      changes.push(["_head", head]);
      const expected = { ...meta.parts, _head: await sha(head) };
      return await sha(
        bytes(
          Object.keys(expected).sort().map((n) => n + ":" + expected[n]).join(
            ",",
          ),
        ),
      );
    }
    return {
      ...s,
      segments,
      changes,
      transferred,
      finish,
      cap,
      overhead: ai || changed.length > 4 || transferred > 16384
        ? Math.max(overheadLimit, charged)
        : charged,
      changedTables: changed.length,
    };
  });
}
async function write(dest, state, oldHash, now, stamp, mac, started, base) {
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
    const inventory = now.finish ? await now.finish(tx) : oldHash;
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
    insist(
      inv.n >= base && inv.n <= base + (now.segments ? maxSlots : 0) &&
        inv.size <= (now.segments && inv.n > base ? maxEncrypted : 2 * ceil),
      "size",
    );
    insist(inv.hash === inventory, "conflict");
    const pin = await rootPin(mac, now.root, inv.hash, now.ms);
    const refund = state.counter && now.changes.length
      ? now.cap - now.transferred + overheadLimit - now.overhead
      : 0;
    insist(Number.isSafeInteger(refund) && refund >= 0, "transfer");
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
export async function capture(
  src,
  dest,
  stamp,
  keys,
  { packRows = true } = {},
) {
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
    insist(
      keys.schema === undefined || [48, 49, 50, 51, 52].includes(keys.schema),
      "schema",
    );
    const tables = keys.schema === 52
      ? goalTables
      : keys.schema === 51
      ? bookTables
      : keys.schema === 50
      ? studyTables
      : legacyTables;
    if (keys.schema >= 50) {
      insist(valid(keys.shape) && valid(keys.history), "schema");
    }
    // Replace ai_jobs with 64 buckets and include the authenticated header.
    const base = tables.length - 1 + 64 + 1;
    const oldHash = await prior(dest, state, mac, keys.segments === true, base);
    const now = await collect(
      src,
      dest,
      state,
      aes,
      started,
      stamp,
      keys,
      packRows,
      tables,
    );
    return await write(dest, state, oldHash, now, stamp, mac, started, base);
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
