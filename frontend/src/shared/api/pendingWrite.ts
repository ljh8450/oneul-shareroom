// Only a digest and a random idempotency key survive a reload in this tab.
// No body, account identifier, attachment, session token or response is persisted.
const namespace = 'oneul.pending.v1.';
const lifetime = 15 * 60_000;
const maximum = 32;

async function digest(data: BufferSource) {
  const bytes = new Uint8Array(await crypto.subtle.digest('SHA-256', data));
  return Array.from(bytes, n => n.toString(16).padStart(2, '0')).join('');
}

export async function pendingWrite(account: string, scope: string, body: string, fallback: string, file?: File | null) {
  const transient = { key: fallback, complete() {} };
  try {
    const storage = window.sessionStorage;
    const fileInfo = file ? [file.name, file.type, file.size, await digest(await file.arrayBuffer())] : null;
    const id = namespace + await digest(new TextEncoder().encode(JSON.stringify([account, scope, body, fileInfo])));
    const now = Date.now();
    const entries: { name: string; expires: number }[] = [];
    let previous: string | undefined;
    for (let i = storage.length - 1; i >= 0; i--) {
      const name = storage.key(i);
      if (!name?.startsWith(namespace)) continue;
      let row;
      try { row = JSON.parse(storage.getItem(name) ?? 'null'); } catch { row = null; }
      if (!row || !Number.isSafeInteger(row.expires) || row.expires <= now || row.expires > now + lifetime ||
        typeof row.key !== 'string' || !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(row.key)) {
        storage.removeItem(name);
      } else if (name === id) previous = row.key;
      else entries.push({ name, expires: row.expires });
    }
    entries.sort((a,b) => a.expires - b.expires);
    while (entries.length >= maximum) storage.removeItem(entries.shift()!.name);
    const key = previous ?? fallback;
    if (!previous) storage.setItem(id, JSON.stringify({ key, expires: now + lifetime }));
    return { key, complete() {
      try {
        if (JSON.parse(storage.getItem(id) ?? 'null')?.key === key) storage.removeItem(id);
      } catch { /* Storage may become unavailable after the request. */ }
    }};
  } catch {
    // Private mode or unavailable storage: keep the existing in-memory retry behavior.
    return transient;
  }
}
