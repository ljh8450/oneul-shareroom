import { useCallback, useEffect, useMemo } from 'react';
import { readTeamFile } from './http';

// Each mounted card owns separate preview and original entries within one budget.
// Never use a disk cache, share across screens,
// or serve bytes on a failed/unauthorized request. Revalidate even on a fresh hit.
type Cached = { bytes: Blob; tag: string };
const entries = new Map<symbol, Cached>();
const limit = 10 * 1024 * 1024;

function cache(key: symbol, file: Cached) {
  entries.delete(key);
  if (file.bytes.size > limit) return;
  let total = file.bytes.size;
  for (const entry of entries.values()) total += entry.bytes.size;
  for (const [oldest, entry] of entries) {
    if (total <= limit && entries.size < 8) break;
    entries.delete(oldest);
    total -= entry.bytes.size;
  }
  entries.set(key, file);
}

// A just-uploaded immutable version can join the same bounded cache. Consume it
// once, in this panel only, and require a matching authorized 304 before reuse.
export function useFileSeed(scope: string) {
  const seed = useMemo(() => {
    const key = Symbol(scope);
    let path = '';
    return {
      set(url: string, bytes: Blob, tag: string) { path = url; cache(key, { bytes, tag }); },
      take(url: string) {
        if (url !== path) return;
        const cached = entries.get(key);
        entries.delete(key);
        return cached;
      },
      clear() { entries.delete(key); },
    };
  }, [scope]);
  useEffect(() => seed.clear, [seed]);
  return seed;
}

export function useTeamFile(path: string, seed?: ReturnType<typeof useFileSeed>) {
  const keys = useMemo(() => ({ preview: Symbol(path), original: Symbol(path) }), [path]);
  const clear = useCallback(() => {
    entries.delete(keys.preview);
    entries.delete(keys.original);
  }, [keys]);
  useEffect(() => clear, [clear]);
  return useCallback(async (signal: AbortSignal, preview = false) => {
    const key = preview ? keys.preview : keys.original;
    const cached = entries.get(key) ?? (!preview ? seed?.take(path) : undefined);
    entries.delete(key);
    let file;
    try {
      file = await readTeamFile(path + (preview ? '?preview=true' : ''), signal, cached?.tag) ?? cached;
      if (!file || signal.aborted) throw new DOMException('Cancelled', 'AbortError');
    } catch (error) {
      clear();
      throw error;
    }
    if (file.tag) cache(key, { bytes: file.bytes, tag: file.tag });
    return file.bytes;
  }, [clear, keys, path, seed]);
}
