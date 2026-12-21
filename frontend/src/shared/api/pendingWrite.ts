// Only a digest and a random idempotency key survive a reload in this tab.
// No body, account identifier, attachment, session token or response is persisted.
const namespace = 'oneul.pending.v1.';
const lifetime = 15 * 60_000;
const maximum = 32;
const deadlines = new Map<string, number>();

function remember(key: string, expires: number) {
  deadlines.set(key, expires);
  if (deadlines.size > maximum) deadlines.delete(deadlines.keys().next().value!);
}

async function digest(data: BufferSource) {
  const bytes = new Uint8Array(await crypto.subtle.digest('SHA-256', data));
  return Array.from(bytes, n => n.toString(16).padStart(2, '0')).join('');
}

export async function pendingWrite(account: string, scope: string, body: string, fallback: string, file?: File | null) {
  const started = Date.now();
  const deadline = deadlines.get(fallback);
  if (deadline !== undefined && (deadline <= started || deadline > started + lifetime)) {
    deadlines.delete(fallback);
    fallback = crypto.randomUUID();
  }
  const transient = () => {
    remember(fallback, deadlines.get(fallback) ?? started + lifetime);
    return { key: fallback, recovered: false, complete() { deadlines.delete(fallback); } };
  };
  try {
    const storage = window.sessionStorage;
    const fileInfo = file ? [file.name, file.type, file.size, await digest(await file.arrayBuffer())] : null;
    const id = namespace + await digest(new TextEncoder().encode(JSON.stringify([account, scope, body, fileInfo])));
    const now = Date.now();
    const entries: { name: string; expires: number }[] = [];
    let previous: { key: string; expires: number } | undefined;
    for (let i = storage.length - 1; i >= 0; i--) {
      const name = storage.key(i);
      if (!name?.startsWith(namespace)) continue;
      let row;
      try { row = JSON.parse(storage.getItem(name) ?? 'null'); } catch { row = null; }
      if (!row || !Number.isSafeInteger(row.expires) || row.expires <= now || row.expires > now + lifetime ||
        typeof row.key !== 'string' || !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(row.key)) {
        if (name === id && row?.key === fallback) fallback = crypto.randomUUID();
        storage.removeItem(name);
      } else if (name === id) previous = row;
      else entries.push({ name, expires: row.expires });
    }
    entries.sort((a,b) => a.expires - b.expires);
    while (entries.length >= maximum) storage.removeItem(entries.shift()!.name);
    const key = previous?.key ?? fallback;
    const expires = previous?.expires ?? deadlines.get(key) ?? now + lifetime;
    remember(key, expires);
    if (!previous) storage.setItem(id, JSON.stringify({ key, expires }));
    return { key, recovered: !!previous && key !== fallback, complete() {
      deadlines.delete(key);
      try {
        if (JSON.parse(storage.getItem(id) ?? 'null')?.key === key) storage.removeItem(id);
      } catch { /* Storage may become unavailable after the request. */ }
    }};
  } catch {
    // Private mode or unavailable storage: keep the existing in-memory retry behavior.
    return transient();
  }
}
