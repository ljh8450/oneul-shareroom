import { useCallback } from 'react';
import type { CatalogPage } from './catalogApi';
import { useTeamAction, useTeamQuery } from './useTeamRequests';

export function useCatalog<T>(read: (cursor: string | null, signal: AbortSignal) => Promise<CatalogPage<T>>,
    active: boolean, checkSession: () => void, revision = 0) {
  const first = useCallback((signal: AbortSignal) => read(null, signal), [read]);
  const query = useTeamQuery(first, active, checkSession, false, revision);
  const more = useTeamAction(checkSession);
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error
    : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;

  function loadMore() {
    const cursor = data?.nextCursor;
    if (!cursor || query.checking) return;
    void more.run(async signal => {
      const page = await read(cursor, signal);
      if (!signal.aborted) query.update(previous => previous.nextCursor === cursor
        ? { items: [...previous.items, ...page.items], nextCursor: page.nextCursor }
        : previous);
    });
  }

  return { ...query, data, error, loadMore, more };
}
