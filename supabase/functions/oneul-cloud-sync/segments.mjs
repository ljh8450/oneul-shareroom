// V4 slots have an encrypted directory of independently replaceable blocks.
// Existing chat/ledger streams keep UTC days and minutes. Study uses wider
// windows so a low-volume day doesn't consume a whole extra slot.
export const series = new Set([
  "write_requests",
  "friend_chat_messages",
  "team_chat_messages",
  "meeting_chat_messages",
]);
export const maxSlots = 192;
export const maxEncrypted = 160 * 1024 * 1024;
export const maxPlain = 288 * 1024 * 1024;
export const studyTable = "study_intervals";
const daily = {
  dayExpr: "floor(extract(epoch FROM r.created_at)/86400)::int",
  minuteExpr:
    "(extract(hour FROM r.created_at)::int*60+extract(minute FROM r.created_at)::int)",
  range:
    " WHERE r.created_at>=to_timestamp($1::bigint*86400) AND r.created_at<to_timestamp(($1::bigint+1)*86400)",
};
// Within a UTC fortnight split each day into 96 stable account buckets.
// This localizes a pause, unlink or erasure even if everyone studied together.
// record_send still detects edits to intervals in older windows.
const study = {
  dayExpr: "floor(extract(epoch FROM r.started_at)/1209600)::int",
  minuteExpr:
    "(floor((extract(epoch FROM r.started_at)-$1::bigint*1209600)/86400)::int*96+" +
    "get_byte(sha256(uuid_send(r.account_id)),0)%96)",
  range:
    " WHERE r.started_at>=to_timestamp($1::bigint*1209600) AND r.started_at<to_timestamp(($1::bigint+1)*1209600)",
};
const fingerprint = "sha256(string_agg(h,''::bytea ORDER BY h))";
const slotName = (table, i) => "v4_" + table + "_" + i;
const directoryLimit = 128 * 1024;
const positive = (n) => Number.isSafeInteger(n) && n > 0;
const cost64 = (n) => Math.ceil(n * 1.38) + 128;

// Called inside the same read-only repeatable-read transaction as the whole-table
// fingerprint. Neither a monotonically increasing primary key nor a client timestamp
// is relied on for correctness. Old minutes can change or disappear.
export async function segmentPatch(ctx, table) {
  const { tx, dest, meta, aes, started, costs, changes, patches, helpers } =
    ctx;
  const {
    insist,
    valid,
    sha,
    seal,
    unseal,
    decode,
    encode,
    from64,
    bytes,
    hex,
    copyRow,
    framePlan,
  } = helpers;
  const isStudy = table === studyTable && meta.schema === 51;
  insist(isStudy || series.has(table), "table");
  const { dayExpr, minuteExpr, range } = isStudy ? study : daily;
  const source = "shareroom_pilot." + table;
  const prev = meta.segments[table] ?? {};
  const next = {};
  const taken = new Set();
  costs.reserve(1024 + (maxSlots + 1) * 96);
  const days = await tx.unsafe(
    "SELECT d,encode(" + fingerprint + ",'hex') digest FROM (SELECT " +
      dayExpr + " d,sha256(record_send(r)) h FROM " + source +
      " r) a GROUP BY d ORDER BY d LIMIT 193",
  );
  insist(days.length <= maxSlots, "size");
  costs.add(1024 + days.length * 96);
  const saveEmpty = async (name) => {
    const blob = await seal(aes, name, new Uint8Array());
    changes.push([name, blob]);
    meta.parts[name] = await sha(blob);
    meta.sizes[name] = 0;
  };
  // Remove the V2/V3 representation on promotion. Granting DELETE is unnecessary.
  if (!meta.segments[table]) {
    await saveEmpty(table);
    if (meta.rows) delete meta.rows[table];
  }
  const todo = [];
  for (const { d, digest } of days) {
    insist(Number.isSafeInteger(d) && valid(digest), "table");
    if (prev[d]) {
      const [i, oldHash] = prev[d];
      insist(
        Number.isInteger(i) && i >= 0 && i < maxSlots && !taken.has(i) &&
          valid(oldHash),
        "integrity",
      );
      taken.add(i);
      if (oldHash === digest) {
        next[d] = prev[d];
        continue;
      }
    }
    todo.push({ d, digest });
  }
  for (const { d, digest } of todo) {
    let i = prev[d]?.[0] ?? 0;
    if (!prev[d]) { while (taken.has(i)) i++; }
    insist(i < maxSlots, "size");
    taken.add(i);
    const name = slotName(table, i);
    const prior = new Map();
    const oldLen = prev[d]?.[2];
    if (prev[d]) {
      insist(
        positive(oldLen) && oldLen <= directoryLimit && valid(meta.parts[name]),
        "integrity",
      );
      costs.add(cost64(oldLen) + 512);
      const [index] = await dest.unsafe(
        "SELECT encode(substring(payload FROM 1 FOR $2::int),'base64') data,octet_length(payload) n FROM sr_cloud.parts WHERE name=$1",
        [name, oldLen],
      );
      insist(index && index.n > oldLen, "integrity");
      const list = decode(
        await unseal(aes, name + ":dir:" + d, from64(index.data)),
      );
      insist(
        Array.isArray(list) && list.length > 0 && list.length <= 1440,
        "integrity",
      );
      let offset = oldLen, last = -1;
      for (const [m, h, n, k] of list) {
        insist(
          Number.isInteger(m) && m > last && m < 1440 && valid(h) &&
            positive(n) && positive(k) && k >= 28,
          "integrity",
        );
        prior.set(m, { h, n, k, offset });
        offset += k;
        last = m;
      }
      insist(offset === index.n, "integrity");
    }
    // Plan the directory read before transmitting its binary digest vector.
    const [num] = await tx.unsafe(
      "SELECT count(distinct " + minuteExpr + ")::int n FROM " + source + " r" +
        range,
      [d],
    );
    insist(num.n > 0 && num.n <= 1440, "table");
    costs.add(cost64(num.n * 36) + 1024);
    const [vector] = await tx.unsafe(
      "SELECT encode(string_agg(int4send(m)||z,''::bytea ORDER BY m),'base64') data FROM (SELECT m," +
        fingerprint + " z FROM (SELECT " + minuteExpr +
        " m,sha256(record_send(r)) h FROM " + source + " r" + range +
        ") x GROUP BY m) y",
      [d],
    );
    const packed = from64(vector.data);
    insist(packed.length === num.n * 36, "table");
    const view = new DataView(packed.buffer, packed.byteOffset, packed.length);
    const parts = [], fresh = new Map();
    for (let j = 0; j < packed.length; j += 36) {
      const m = view.getInt32(j), h = hex(packed.subarray(j + 4, j + 36));
      insist(m >= 0 && m < 1440 && m > (parts.at(-1)?.m ?? -1), "table");
      const old = prior.get(m);
      if (old?.h !== h) fresh.set(m, []);
      parts.push({ m, h, old });
    }
    if (fresh.size) {
      const filter = range + " AND " + minuteExpr +
        "=ANY(string_to_array($2,',')::int[])";
      const args = [d, Array.from(fresh.keys()).join(",")];
      const [plan] = await tx.unsafe(framePlan(table, filter), args);
      costs.plan(
        Number(plan.n),
        1024 + 96 * plan.w + Number(plan.k) * (16 + 4 * plan.w),
      );
      const rows = await tx.unsafe(
        "SELECT " + minuteExpr + ",r.* FROM " + source + " r" + filter,
        args,
      ).raw();
      insist(rows.length === Number(plan.k), "table");
      for (const [minute, ...fields] of rows) {
        const m = Number(new TextDecoder().decode(minute));
        insist(fresh.has(m), "table");
        fresh.get(m).push(copyRow(fields));
      }
    }
    const entries = [], chunks = [];
    let clear = 0;
    for (const { m, h, old } of parts) {
      if (old?.h === h) {
        entries.push([m, h, old.n, old.k]);
        chunks.push(old);
        clear += old.n;
      } else {
        const data = bytes(fresh.get(m).join(""));
        insist(data.length > 0, "table");
        costs.copy(data.length);
        const blob = await seal(
          aes,
          name + ":minute:" + d + ":" + m + ":" + h,
          data,
        );
        entries.push([m, h, data.length, blob.length]);
        chunks.push(blob);
        clear += data.length;
      }
    }
    const index = await seal(aes, name + ":dir:" + d, encode(entries));
    insist(index.length <= directoryLimit && clear <= 32 * 1024 * 1024, "size");
    const slices = [[-1, index.length]], add = [index];
    let inserted = index.length, total = inserted;
    for (const chunk of chunks) {
      if (chunk instanceof Uint8Array) {
        slices.push([-1 - inserted, chunk.length]);
        add.push(chunk);
        inserted += chunk.length;
        total += chunk.length;
      } else {
        const tail = slices.at(-1);
        if (tail[0] > 0 && tail[0] + tail[1] === chunk.offset + 1) {
          tail[1] += chunk.k;
        } else slices.push([chunk.offset + 1, chunk.k]);
        total += chunk.k;
      }
    }
    insist(
      total <= 16 * 1024 * 1024 && performance.now() - started < 39500,
      "size",
    );
    const added = new Uint8Array(await new Blob(add).arrayBuffer());
    next[d] = [i, digest, index.length];
    meta.sizes[name] = clear;
    if (inserted === total) {
      meta.parts[name] = await sha(added);
      changes.push([name, added]);
    } else {
      patches.push(helpers.rebuild(meta, name, added, slices, total));
    }
  }
  // Preserve a dense, bounded slot inventory. Reclaimed slots keep only an
  // authenticated empty value until the next day reuses them.
  for (const [i] of Object.values(prev)) {
    if (!taken.has(i)) await saveEmpty(slotName(table, i));
  }
  meta.segments[table] = next;
}
