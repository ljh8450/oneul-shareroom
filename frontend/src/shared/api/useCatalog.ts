import { useCallback, useRef } from 'react';
import { useTeamAction, useTeamQuery } from './useTeamRequests';

export type CatalogPage<T> = { items: T[]; nextCursor: string | null };

export function useCatalog<T>(read: (cursor: string | null, signal: AbortSignal) => Promise<CatalogPage<T>>,
    active: boolean, checkSession: () => void, revision = 0, itemCursor?: (item: T) => string) {
  const loaded = useRef<{ read: typeof read; through: string; extend: boolean } | null>(null);
  const readCatalog = useCallback(async (signal: AbortSignal) => {
    const range = loaded.current;
    let page = await read(null, signal);
    if (!itemCursor || range?.read !== read) return page;

    const items: T[] = [];
    // New items can shift the oldest loaded entry past its former page.
    while (!signal.aborted) {
      const boundary = page.items.findIndex(item => itemCursor(item) === range.through);
      if (boundary >= 0) {
        items.push(...page.items.slice(0, boundary + 1));
        const nextCursor = boundary + 1 < page.items.length ? range.through : page.nextCursor;
        if (!range.extend || !nextCursor) return { items, nextCursor };

        const older = await read(nextCursor, signal);
        const last = older.items.at(-1);
        if (!signal.aborted && loaded.current === range) {
          loaded.current = { read, through: last ? itemCursor(last) : range.through, extend: false };
        }
        return { items: [...items, ...older.items], nextCursor: older.nextCursor };
      }
      items.push(...page.items);
      if (!page.nextCursor) return { items, nextCursor: null };
      page = await read(page.nextCursor, signal);
    }
    return page;
  }, [read, itemCursor]);
  const query = useTeamQuery(readCatalog, active, checkSession, Boolean(itemCursor), revision);
  const more = useTeamAction(checkSession);
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error
    : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;

  function loadMore() {
    const cursor = data?.nextCursor;
    if (!cursor || query.checking) return;
    if (itemCursor) {
      loaded.current = { read, through: cursor, extend: true };
      query.reload();
      return;
    }
    void more.run(async signal => {
      const page = await read(cursor, signal);
      if (!signal.aborted) query.update(previous => previous.nextCursor === cursor
        ? { items: [...previous.items, ...page.items], nextCursor: page.nextCursor }
        : previous);
    });
  }

  return { ...query, data, error, loadMore, more };
}
