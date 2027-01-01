import { createContext, useContext, useLayoutEffect, useState } from 'react';

type Tab = 'list' | 'friends' | 'inbox';
type Summary = { count: number; extra: number; until: number };
type Cache = Map<Tab, Summary>;
export const Recent = createContext<Cache | null>(null);

function onInvalidation(clear: () => void) {
  const events = new AbortController();
  const options = { signal: events.signal };
  document.addEventListener('visibilitychange', clear, options);
  window.addEventListener('pagehide', clear, options);
  window.addEventListener('shareroom:inbox-changed', clear, options);
  window.addEventListener('shareroom:friends-changed', clear, options);
  navigator.serviceWorker?.addEventListener?.('message', clear, options);
  return () => events.abort();
}

// Belongs to the account-keyed workspace. Never store names, IDs, links or text.
export function useRecentTabs(keep: boolean) {
  const [cache] = useState<Cache>(() => new Map());
  useLayoutEffect(() => {
    const reset = () => cache.clear();
    if (!keep || document.hidden) reset();
    const stop = onInvalidation(reset);
    return () => {
      stop();
      reset();
    };
  }, [cache, keep]);
  return cache;
}

// Undefined means still reading. Null means the result was invalidated.
export function useRemember(tab: Tab, source: unknown, count: number | null | undefined, extra = 0) {
  const cache = useContext(Recent);
  useLayoutEffect(() => {
    if (!cache || count === undefined) return;
    if (count === null || document.hidden) cache.delete(tab);
    else cache.set(tab, { count, extra, until: performance.now() + 12000 });
  }, [cache, tab, source, count, extra]);
}

export function RecentSummary({ tab }: { tab: Tab }) {
  const cache = useContext(Recent);
  const [item, set] = useState(() => cache?.get(tab));
  useLayoutEffect(() => {
    if (!item) return;
    const clear = () => set(undefined);
    const timer = setTimeout(clear, Math.max(0, item.until - performance.now()));
    const stop = onInvalidation(clear);
    return () => {
      clearTimeout(timer);
      stop();
    };
  }, [item]);
  if (!item || document.hidden || item.until <= performance.now() || cache?.get(tab) !== item) return null;
  const {count, extra} = item;
  return <div className="team-card" role="status" data-recent-summary="">
    <strong>{tab === 'list' ? `참여 중인 팀 ${count}개 · 팀장 ${extra}개`
      : tab === 'friends' ? `친구 ${count}명 · 받은 요청 ${extra}건`
      : `읽지 않은 알림 ${count}건`}</strong>
    <div>최근 요약 · 업데이트 중</div>
  </div>;
}
