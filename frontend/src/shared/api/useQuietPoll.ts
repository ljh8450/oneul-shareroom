import { useEffect, useRef } from 'react';
import type { Dispatch, SetStateAction } from 'react';
import type { useTeamQuery } from './useTeamRequests';
import { TeamApiError } from './http';

const delays = {
  friends: [12_000, 300_000],
  badge: [60_000, 300_000],
  interactions: [20_000, 120_000],
  liveStages: [10_000, 120_000],
} as const;

type Query<T> = Pick<ReturnType<typeof useTeamQuery<T>>, 'checking' | 'result'>;

// One timer per completed read. Only repeated, successful JSON responses
// slow down. Manual refreshes and workspace revalidation stay immediate.
export function useQuietPoll<T>(surface: keyof typeof delays, active: boolean,
    { checking, result }: Query<T>, refresh: Dispatch<SetStateAction<number>>, urgent = false) {
  const previous = useRef<{ result: Query<T>['result']; delay: number } | null>(null);
  useEffect(() => {
    if (!active) { previous.current = null; return; }
    if (checking || result.kind === 'loading') return;
    const [first, max] = delays[surface];
    const last = previous.current;
    const failure = result.kind === 'error' ? result.error : result.refreshFailure?.error;
    let delay: number = first;
    if (!urgent && result.kind === 'ready' && !result.refreshFailure && last?.result.kind === 'ready'
      && !last.result.refreshFailure) {
      if (last.result === result) delay = last.delay;
      else if (JSON.stringify(last.result.data) === JSON.stringify(result.data)) delay = Math.min(max, last.delay * 2);
    }
    previous.current = { result, delay };
    const retry = failure instanceof TeamApiError ? failure.retrySeconds ?? 0 : 0;
    const poll = () => { if (!document.hidden) refresh(n => n + 1); };
    // Desynchronise background timers after a shared login or tab restore. Never shorten
    // Retry-After, delay a manual read or change the fast path for an active presentation.
    const early = !failure && !urgent ? Math.floor(Math.random() * 1000) : 0;
    const timer = window.setTimeout(poll, Math.min(2_147_483_647, Math.max(delay - early, retry * 1000)));
    // Returning to a visible tab already rechecks the account, then reloads
    // this query via WorkspaceRefresh. Avoid racing that check with another GET.
    if (failure && !retry) window.addEventListener('online', poll, { once: true });
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener('online', poll);
    };
  }, [surface, active, checking, result, refresh, urgent]);
}
