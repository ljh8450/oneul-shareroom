import { useCallback, useContext, useEffect, useState } from 'react';
import { readTeamJson, TeamApiError } from '../../shared/api/http';
import { usePageQuery, WorkspaceRefresh } from '../../shared/api/useTeamRequests';

type Counts = { viewer: string; notices: number; interactions: number };
const changeEvent = 'shareroom:inbox-changed';
export function refreshInbox() {
  window.dispatchEvent(new Event(changeEvent));
}

export function useInboxRefresh(active: boolean, delay: number) {
  const [tick, setTick] = useState(0);
  const listening = useContext(WorkspaceRefresh).navigating || active;
  useEffect(() => {
    if (!listening) return;
    const refresh = () => { if (!document.hidden) setTick(value => value + 1); };
    const changed = (event: MessageEvent) => { if (event.data === 'inbox-changed') refresh(); };
    const timer = delay ? window.setInterval(refresh, delay) : undefined;
    navigator.serviceWorker?.addEventListener?.('message', changed);
    window.addEventListener(changeEvent, refresh);
    return () => {
      window.clearInterval(timer);
      navigator.serviceWorker?.removeEventListener?.('message', changed);
      window.removeEventListener(changeEvent, refresh);
    };
  }, [listening, delay]);
  return tick;
}

// Only counts are needed outside the inbox. A failed check is not a zero count.
export function InboxBadge({ accountId, active, opened, checkSession }: {
  accountId: string; active: boolean; opened: boolean; checkSession: () => void;
}) {
  const tick = useInboxRefresh(active, 60000);
  const read = useCallback(async (signal: AbortSignal) => {
    const data = await readTeamJson<Counts>('/api/inbox/unread-count', signal);
    if (data.viewer !== accountId) throw new TeamApiError(403, 'FORBIDDEN');
    return data.interactions + data.notices;
  }, [accountId]);
  // Opening or leaving the inbox also rechecks items read from another screen.
  const { result } = usePageQuery(read, active, checkSession, true, tick * 2 + Number(opened));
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
