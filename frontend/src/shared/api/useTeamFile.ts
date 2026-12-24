import { useCallback, useEffect, useMemo } from 'react';
import { readTeamFile } from './http';

// Each mounted card owns one entry. Never use a disk cache, share across screens,
// or serve bytes on a failed/unauthorized request. Revalidate even on a fresh hit.
const entries = new Map<symbol, { preview: boolean; bytes: Blob; tag: string }>();
const limit = 10 * 1024 * 1024;

export function useTeamFile(path: string) {
  const key = useMemo(() => Symbol(path), [path]);
  useEffect(() => () => { entries.delete(key); }, [key]);
  return useCallback(async (signal: AbortSignal, preview = false) => {
    const current = entries.get(key);
    entries.delete(key);
    const cached = current?.preview === preview ? current : null;
    const result = await readTeamFile(path + (preview ? '?preview=true' : ''), signal, cached?.tag);
    const file = result ?? cached;
    if (!file || signal.aborted) throw new DOMException('Cancelled', 'AbortError');
    if (file.tag && file.bytes.size <= limit) {
      let total = file.bytes.size;
      for (const entry of entries.values()) total += entry.bytes.size;
      for (const [oldest, entry] of entries) {
        if (total <= limit && entries.size < 8) break;
        entries.delete(oldest);
        total -= entry.bytes.size;
      }
      entries.set(key, { preview, bytes: file.bytes, tag: file.tag });
    }
    return file.bytes;
  }, [key, path]);
}
