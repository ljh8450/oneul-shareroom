import { useCallback, useContext, useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { Dispatch, SetStateAction } from 'react';
import { refreshView, TeamApiError } from '../../shared/api/http';
import { useQuietPoll } from '../../shared/api/useQuietPoll';
import { withTimeout } from '../../shared/api/session';
import { usePageQuery, WorkspaceRefresh } from '../../shared/api/useTeamRequests';
import { useOpeningPanels } from '../today/openingPanels';
import { requestLiveBadge } from '../chat/liveBadge';

type Counts = { viewer: string; notices: number; interactions: number };
export function refreshInbox(manual = false) {
  window.dispatchEvent(new CustomEvent('shareroom:inbox-changed', { detail: { manual } }));
}

// Only visible messages with a scheduled read can absorb a push. Keep no
// room or message IDs here. Use an ordinal even if the browser rounds time.
let order = 0;
type PlannedRead = { accountId: string; started?: number };
const planned = new Set<PlannedRead>();
export function planRead(accountId: string) {
  const read: PlannedRead = { accountId };
  planned.add(read);
  return {
    start: () => readReceipt(read),
    finish: () => planned.delete(read),
  };
}
type Receipt = { accountId: string; count: number; started: number };
function readReceipt(read: PlannedRead) {
  const { accountId } = read;
  const started = ++order;
  read.started = started;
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
    checking: boolean, refresh: Dispatch<SetStateAction<number>>, badgeViewer?: string,
    accept?: (receipt: Receipt) => boolean, tryPush?: () => boolean) {
  const apply = useRef(accept);
  useEffect(() => { apply.current = accept; }, [accept]);
  const [pending, setPending] = useState<'push' | 'http' | null>(null);
  const listening = useContext(WorkspaceRefresh).navigating || active;
  useEffect(() => {
    if (!listening) return;
    let timer: number | undefined;
    let latestPush = 0;
    let waiting = false;
    function clearTimer() {
      window.clearTimeout(timer);
      timer = undefined;
      waiting = false;
      latestPush = 0;
    }
    function reset() {
      clearTimer();
      setPending(null);
    }
    function requestCount() {
      const push = !!latestPush;
      clearTimer();
      // A push cannot downgrade a pending local refresh to a socket request.
      if (!document.hidden) setPending(previous => push && previous !== 'http' ? 'push' : 'http');
    }
    function checkPush() {
      // Keep the original 500ms path for unseen messages and item lists.
      // Wait at most 12s for the existing read batch plus 2s for its POST.
      if (latestPush && badgeViewer && [...planned].some(read => read.accountId === badgeViewer
          && (!read.started || read.started > latestPush))) {
        waiting = true;
        timer = window.setTimeout(requestCount, 13_500);
      } else requestCount();
    }
    function schedule(event: Event) {
      if (document.hidden) return;
      const receipt = event instanceof CustomEvent && event.detail?.receipt;
      if (receipt && apply.current?.(receipt)) {
        // A push arriving after the POST began may describe a later write.
        if (!latestPush) return;
        if (receipt.started > latestPush) {
          clearTimer();
          return;
        }
      }
      if (event instanceof CustomEvent && event.detail?.manual) {
        reset();
        refresh(value => value + 1);
      } else if (event instanceof MessageEvent && badgeViewer) {
        if (timer === undefined || latestPush) latestPush = ++order;
        if (timer === undefined) timer = window.setTimeout(checkPush, 500);
      } else {
        latestPush = 0;
        if (waiting) requestCount();
        else if (timer === undefined) timer = window.setTimeout(requestCount, 500);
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
  }, [listening, eventName, refresh, badgeViewer]);
  useEffect(() => {
    if (!pending || checking || !listening) return;
    setPending(null);
    if (!document.hidden && !(pending === 'push' && tryPush?.())) refresh(value => value + 1);
  }, [pending, checking, listening, refresh, tryPush]);
}

// Only counts are needed outside the inbox. A failed check is not a zero count.
export function InboxBadge({ accountId, active, opened, checkSession }: {
  accountId: string; active: boolean; opened: boolean; checkSession: () => void;
}) {
  const [poll, refresh] = useState(0);
  const panel = useOpeningPanels();
  const lastCount = useRef(0);
  const counts = useRef<Counts | undefined>(undefined);
  const pendingBadge = useRef<ReturnType<typeof requestLiveBadge>>(null);
  const { workspaceRevision, checkingSession, navigating } = useContext(WorkspaceRefresh);
  // Workspace checks, visibility restoration, navigation and ordinary HTTP
  // refreshes own their results even if a previous socket reply arrives late.
  useLayoutEffect(() => {
    // Outside the inbox usePageQuery stays enabled across page changes.
    // Hand an unresolved push to HTTP before the old room disconnects.
    if (pendingBadge.current && navigating && !opened) refresh(value => value + 1);
    pendingBadge.current = null;
  }, [accountId, active, opened, poll, workspaceRevision, checkingSession, navigating]);
  useLayoutEffect(() => () => { pendingBadge.current = null; }, []);
  const read = useCallback(async (signal: AbortSignal) => {
    const previous = counts.current?.viewer === accountId ? counts.current : undefined;
    const data = await withTimeout(signal, 20_000, child =>
      panel('badge', child, () => refreshView('/api/inbox/unread-count', child, accountId, previous,
        value => value.notices + ':' + value.interactions), undefined, accountId));
    signal.throwIfAborted();
    if (data.viewer !== accountId) throw new TeamApiError(403, 'FORBIDDEN');
    counts.current = data;
    lastCount.current = ++order;
    return data.interactions + data.notices;
  }, [accountId, panel]);
  // Opening or leaving the inbox also rechecks items read from another screen.
  const query = usePageQuery(read, active, checkSession, true, poll * 2 + Number(opened));
  useChangeRefresh('inbox-changed', active, query.checking, refresh, accountId, receipt => {
    // Overlapping reads, receipts or a different viewer require a fresh count.
    if (!active || receipt.accountId !== accountId || query.checking || query.result.kind !== 'ready'
        || query.result.refreshFailure || receipt.started <= lastCount.current) return false;
    lastCount.current = ++order;
    if (receipt.count !== query.result.data) query.update(() => receipt.count);
    return true;
  }, () => {
    if (!active || opened || checkingSession || navigating || query.checking ||
        query.result.kind !== 'ready' || query.result.refreshFailure) return false;
    const request = pendingBadge.current = requestLiveBadge(accountId);
    if (!request) return false;
    const started = ++order;
    const previous = query.result.data;
    void request.result.then(count => {
      if (pendingBadge.current !== request) return;
      pendingBadge.current = null;
      if (document.hidden) return;
      if (count === null || !request.current() || started <= lastCount.current) {
        refresh(value => value + 1);
        return;
      }
      lastCount.current = ++order;
      if (count !== previous) query.update(() => count);
    });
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
