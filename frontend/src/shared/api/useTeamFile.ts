import { useCallback, useEffect, useMemo } from 'react';
import { readTeamFile } from './http';

// Each mounted card owns separate preview and original entries within one budget.
// Never use a disk cache, share across screens,
// or serve bytes on a failed/unauthorized request. Revalidate even on a fresh hit.
const entries = new Map<symbol, { bytes: Blob; tag: string }>();
const limit = 10 * 1024 * 1024;

export function useTeamFile(path: string) {
  const keys = useMemo(() => ({ preview: Symbol(path), original: Symbol(path) }), [path]);
  const clear = useCallback(() => {
    entries.delete(keys.preview);
    entries.delete(keys.original);
  }, [keys]);
  useEffect(() => clear, [clear]);
  return useCallback(async (signal: AbortSignal, preview = false) => {
    const key = preview ? keys.preview : keys.original;
    const cached = entries.get(key);
    entries.delete(key);
    let file;
    try {
      file = await readTeamFile(path + (preview ? '?preview=true' : ''), signal, cached?.tag) ?? cached;
      if (!file || signal.aborted) throw new DOMException('Cancelled', 'AbortError');
    } catch (error) {
      clear();
      throw error;
    }
    if (file.tag && file.bytes.size <= limit) {
      let total = file.bytes.size;
      for (const entry of entries.values()) total += entry.bytes.size;
      for (const [oldest, entry] of entries) {
        if (total <= limit && entries.size < 8) break;
        entries.delete(oldest);
        total -= entry.bytes.size;
      }
      entries.set(key, { bytes: file.bytes, tag: file.tag });
    }
    return file.bytes;
  }, [clear, keys, path]);
}
