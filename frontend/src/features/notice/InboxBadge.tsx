import { useCallback, useContext, useEffect, useRef, useState } from 'react';
import type { Dispatch, SetStateAction } from 'react';
import { readTeamJson, TeamApiError } from '../../shared/api/http';
import { useQuietPoll } from '../../shared/api/useQuietPoll';
import { withTimeout } from '../../shared/api/session';
import { usePageQuery, WorkspaceRefresh } from '../../shared/api/useTeamRequests';

type Counts = { viewer: string; notices: number; interactions: number };
export function refreshInbox(manual = false) {
  window.dispatchEvent(new CustomEvent('shareroom:inbox-changed', { detail: { manual } }));
}

type Receipt = { accountId: string; count: number; started: number };
export function readReceipt(accountId: string) {
  const started = performance.now();
  return (response: Response) => {
    const value = response.headers.get('X-Inbox-Count');
    if (response.headers.get('X-Inbox-Viewer') !== accountId || !value || !/^\d+$/.test(value)
        || !Number.isSafeInteger(Number(value))) return refreshInbox();
    const receipt: Receipt = { accountId, count: Number(value), started };
    window.dispatchEvent(new CustomEvent('shareroom:inbox-changed', { detail: { receipt } }));
  };
}

// Push and local read receipts often announce the same change. Use a fixed
// window (a continuous stream must not starve the final read), then wait for
// any in-flight request instead of repeatedly aborting slow connections.
export function useChangeRefresh(eventName: 'inbox-changed' | 'friends-changed', active: boolean,
    checking: boolean, refresh: Dispatch<SetStateAction<number>>, accept?: (receipt: Receipt) => boolean) {
  const apply = useRef(accept);
  useEffect(() => { apply.current = accept; }, [accept]);
  const [pending, setPending] = useState(false);
  const listening = useContext(WorkspaceRefresh).navigating || active;
  useEffect(() => {
    if (!listening) return;
    let timer: number | undefined;
    function reset() {
      window.clearTimeout(timer);
      timer = undefined;
      setPending(false);
    }
    function schedule(event: Event) {
      if (document.hidden) return;
      if (event instanceof CustomEvent && event.detail?.receipt && apply.current?.(event.detail.receipt)) return;
      if (event instanceof CustomEvent && event.detail?.manual) {
        reset();
        refresh(value => value + 1);
      } else if (timer === undefined) {
        timer = window.setTimeout(() => {
          timer = undefined;
          if (!document.hidden) setPending(true);
        }, 500);
      }
    }
    const changed = (event: MessageEvent) => { if (event.data === eventName) schedule(event); };
    navigator.serviceWorker?.addEventListener?.('message', changed);
    window.addEventListener('shareroom:' + eventName, schedule);
    document.addEventListener('visibilitychange', reset);
    return () => {
      reset();
      navigator.serviceWorker?.removeEventListener?.('message', changed);
      window.removeEventListener('shareroom:' + eventName, schedule);
      document.removeEventListener('visibilitychange', reset);
    };
  }, [listening, eventName, refresh]);
  useEffect(() => {
    if (!pending || checking || !listening) return;
    setPending(false);
    if (!document.hidden) refresh(value => value + 1);
  }, [pending, checking, listening, refresh]);
}

// Only counts are needed outside the inbox. A failed check is not a zero count.
export function InboxBadge({ accountId, active, opened, checkSession }: {
  accountId: string; active: boolean; opened: boolean; checkSession: () => void;
}) {
  const [poll, refresh] = useState(0);
  const lastCount = useRef(0);
  const read = useCallback(async (signal: AbortSignal) => {
    const data = await withTimeout(signal, 20_000, child => readTeamJson<Counts>('/api/inbox/unread-count', child));
    if (data.viewer !== accountId) throw new TeamApiError(403, 'FORBIDDEN');
    lastCount.current = performance.now();
    return data.interactions + data.notices;
  }, [accountId]);
  // Opening or leaving the inbox also rechecks items read from another screen.
  const query = usePageQuery(read, active, checkSession, true, poll * 2 + Number(opened));
  useChangeRefresh('inbox-changed', active, query.checking, refresh, receipt => {
    // Overlapping reads, receipts or a different viewer require a fresh count.
    if (!active || receipt.accountId !== accountId || query.checking || query.result.kind !== 'ready'
        || query.result.refreshFailure || receipt.started <= lastCount.current) return false;
    lastCount.current = performance.now();
    if (receipt.count !== query.result.data) query.update(() => receipt.count);
    return true;
  });
  useQuietPoll('badge', active, query, refresh);
  const { result } = query;
  const count = active && result.kind === 'ready' && !result.refreshFailure ? result.data : null;

  useEffect(() => {
    if (count == null || !Number.isSafeInteger(count)) return;
    const update = count ? navigator.setAppBadge?.(count) : navigator.clearAppBadge?.();
    void update?.catch(() => {});
  }, [count]);
  useEffect(() => () => { void navigator.clearAppBadge?.().catch(() => {}); }, [accountId]);

  if (!count || count < 0) return null;
  return <span id="inbox-unread" role="img" className="inbox-badge" aria-label={'읽지 않은 알림 ' + count + '건'}>
    {count > 99 ? '99+' : count}
  </span>;
}
