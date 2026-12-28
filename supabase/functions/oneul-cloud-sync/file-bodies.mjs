// V5 retains V4's exact source schema, row digests and B table names. Each
// file part is one sealed directory followed by scoped, sealed byte strings.
// No file names, IDs or hashes are persisted in the clear on B.
export const fileTables = ["file_assets", "chat_attachments"];
const hash = "sha256(record_send(r))";
const filter = " WHERE encode(" + hash +
  ",'hex')=ANY(string_to_array($1,','))";
const columns = {
  file_assets: {
    prefix: 10,
    body: "content",
    length: "size",
    title: "name",
    fields: "r.id,r.root_id,r.source_file_id,r.version,r.owner_id,r.team_id," +
      "r.meeting_id,r.kind,r.name,r.content_type,r.size,r.created_at,r.revoked_at",
    scope: "r.owner_id::text||':'||coalesce(r.team_id::text,'personal')",
  },
  chat_attachments: {
    prefix: 6,
    body: "payload",
    length: "byte_count",
    title: "file_name",
    fields:
      "r.file_id,r.friend_message_id,r.team_message_id,r.meeting_message_id," +
      "r.file_name,r.content_type,r.byte_count",
    scope: `COALESCE(
      (SELECT 'friend:'||friendship_id||':'||author_id
       FROM shareroom_pilot.friend_chat_messages WHERE id=r.friend_message_id),
      (SELECT 'team:'||team_id||':'||author_membership_id
       FROM shareroom_pilot.team_chat_messages WHERE id=r.team_message_id),
      (SELECT 'meeting:'||meeting_id||':'||author_membership_id
       FROM shareroom_pilot.meeting_chat_messages WHERE id=r.meeting_message_id))`,
  },
};
const maxRows = 1024;
const maxDirectory = 128 * 1024;
const maxPart = 16 * 1024 * 1024;
const maxCopy = 64 * 1024 * 1024;
const validKey = (id) => typeof id === "string" && /^[a-f0-9]{128}$/.test(id);
const positive = (n) => Number.isSafeInteger(n) && n > 0;
const b64Length = (n) => Math.ceil(n * 1.36) + 8; // PG wraps at 76

export async function filePatch(ctx, name) {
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
    rebuild,
  } = helpers;
  insist(fileTables.includes(name), "table");
  insist([48, 49, 50, 51, 52].includes(ctx.schema), "schema");
  const spec = columns[name];
  const extra = name === "file_assets" && ctx.schema !== 48
    ? ",r.preparation_id,r.goal_id"
    : "";
  const table = " FROM shareroom_pilot." + name + " r";
  const prior = meta.files?.[name];
  costs.add(1024);
  const [stats] = await tx.unsafe(
    "SELECT count(*)::int n,coalesce(max(r." + spec.length + "),0) largest," +
      "coalesce(sum(r." + spec.length + "),0)::text total" + table,
  );
  // Leave small rows on the existing path. Empty tables use the legacy
  // empty representation so the last reference leaves no body on B.
  if (!stats.n) {
    if (prior) {
      delete meta.files[name];
      if (!Object.keys(meta.files).length) delete meta.files;
    }
    return false;
  }
  if (!prior && (stats.largest < 16 * 1024 || stats.n > maxRows)) return false;
  insist(stats.n <= maxRows && Number(stats.total) * 2 <= maxCopy, "size");
  costs.add(1024 + b64Length(stats.n * 32));
  const [result] = await tx.unsafe(
    "SELECT encode(string_agg(h,''::bytea ORDER BY h),'base64') list FROM " +
      "(SELECT " + hash + " h" + table + ") q",
  );
  const raw = from64(result.list);
  insist(
    raw.length === stats.n * 32 && await sha(raw) === meta.data[name],
    "table",
  );
  const previous = new Map(), available = new Map();
  if (prior) {
    const [length, total] = prior;
    insist(
      positive(length) && length <= maxDirectory && positive(total) &&
        total <= maxPart && length < total,
      "integrity",
    );
    costs.add(1024 + b64Length(length));
    const [saved] = await dest.unsafe(
      "SELECT encode(substring(payload FROM 1 FOR $2::int),'base64') data " +
        "FROM sr_cloud.parts WHERE name=$1 AND octet_length(payload)=$3",
      [name, length, total],
    );
    insist(saved, "integrity");
    const clear = await unseal(aes, name + ":files", from64(saved.data));
    insist(clear.length <= 1024 * 1024, "size");
    const [rows, bodies] = decode(clear);
    insist(rows.length <= maxRows && bodies.length <= rows.length, "integrity");
    let offset = length;
    for (const [id, n, k] of bodies) {
      insist(
        validKey(id) && !available.has(id) && positive(n) &&
          n <= 10485760 && positive(k) && k >= 28,
        "integrity",
      );
      available.set(id, { n, k, offset });
      offset += k;
    }
    insist(offset === total, "integrity");
    for (const row of rows) {
      insist(
        valid(row[0]) && available.has(row[1]) && !previous.has(row[0]),
        "integrity",
      );
      previous.set(row[0], row);
    }
  }
  const rows = new Map(), needed = new Map(), fresh = new Set();
  for (let i = 0; i < raw.length; i += 32) {
    const h = hex(raw.subarray(i, i + 32));
    const row = previous.get(h);
    if (!row) fresh.add(h);
    else {
      rows.set(h, row);
      needed.set(row[1], available.get(row[1]));
    }
  }
  if (fresh.size) {
    const args = [[...fresh].join(",")];
    const [names] = await tx.unsafe(
      "SELECT sum(octet_length(r." + spec.title + "))::int n" + table + filter,
      args,
    );
    // Fixed-width UUIDs, timestamps, media type and digest text plus escaped
    // file names. Do not read an unbounded list before reserving its cost.
    costs.plan(fresh.size * 768 + names.n * 2, 4096 + fresh.size * 96);
    const items = await tx.unsafe(
      "SELECT encode(" + hash + ",'hex'),encode(sha256(convert_to(" +
        spec.scope + ",'UTF8'))||sha256(r." + spec.body + "),'hex')," +
        spec.fields + extra + table + filter,
      args,
    ).raw();
    insist(items.length === fresh.size, "table");
    const text = new TextDecoder();
    for (const [first, second, ...fields] of items) {
      const h = text.decode(first), id = text.decode(second);
      const n = Number(text.decode(fields[spec.prefix]));
      insist(
        validKey(id) && fresh.has(h) && !rows.has(h) &&
          positive(n) && n <= 10485760,
        "table",
      );
      const before = copyRow(fields.slice(0, spec.prefix)).slice(0, -1) + "\t";
      const after = "\t" + copyRow(fields.slice(spec.prefix));
      costs.copy(192 + bytes(before + after).length);
      rows.set(h, [h, id, before, after]);
      const old = needed.get(id) ?? available.get(id);
      insist(!old || old.n === n, "integrity");
      needed.set(id, old ?? { n, h });
    }
  }
  // One payload per distinct scoped hash. Reserve the *larger* original
  // COPY hex size before requesting the more compact base64 representation.
  const requests = new Map();
  let required = 0;
  for (const [id, body] of needed) {
    if (body.h) {
      requests.set(body.h, id);
      required += body.n * 2 + 3;
    }
  }
  if (requests.size) {
    costs.plan(required, 2048 + requests.size * 96);
    const values = await tx.unsafe(
      "SELECT encode(" + hash + ",'hex') h,encode(r." + spec.body +
        ",'base64') data" + table + filter,
      [[...requests.keys()].join(",")],
    );
    for (const { h, data } of values) {
      const id = requests.get(h), body = needed.get(id);
      const payload = from64(data);
      insist(
        body && payload.length === body.n &&
          await sha(payload) === id.slice(64),
        "integrity",
      );
      costs.copy(payload.length * 2 + 3);
      body.blob = await seal(aes, name + ":body:" + id, payload);
      body.k = body.blob.length;
      requests.delete(h);
    }
    insist(!requests.size, "table");
  }
  const records = [...rows.values()].sort(([a], [b]) => a < b ? -1 : 1);
  // Keep previous body order. In an append-only tick all existing TOAST
  // data then comes from a single range, even as record hashes reorder.
  const ordered = [...needed].sort(([, a], [, b]) =>
    (a.offset ?? maxPart) - (b.offset ?? maxPart)
  );
  const directory = encode([
    records,
    ordered.map(([id, { n, k }]) => [id, n, k]),
  ]);
  insist(directory.length <= 1024 * 1024, "size");
  const index = await seal(aes, name + ":files", directory);
  insist(index.length <= maxDirectory, "size");
  let total = index.length, inserted = total, plain = 0;
  const slices = [[-1, index.length]], added = [index];
  for (const [, { k, offset, blob }] of ordered) {
    if (blob) {
      added.push(blob);
      slices.push([-1 - inserted, k]);
      inserted += k;
    } else {
      const tail = slices.at(-1);
      if (tail[0] > 0 && tail[0] + tail[1] === offset + 1) tail[1] += k;
      else slices.push([offset + 1, k]);
    }
    total += k;
  }
  for (const [, id, before, after] of records) {
    plain += bytes(before + after).length + 3 + needed.get(id).n * 2;
  }
  insist(rows.size === stats.n && total <= maxPart && plain <= maxCopy, "size");
  insist(performance.now() - started < 39500, "deadline");
  if (meta.rows) delete meta.rows[name];
  meta.files ??= {};
  meta.files[name] = [index.length, total];
  meta.sizes[name] = plain;
  const payload = new Uint8Array(await new Blob(added).arrayBuffer());
  if (prior) patches.push(rebuild(meta, name, payload, slices, total));
  else {
    insist(payload.length === total, "size");
    meta.parts[name] = await sha(payload);
    changes.push([name, payload]);
  }
  return true;
}
