import { createContext, useContext } from 'react';
import { readTeamJson, TeamApiError } from '../../shared/api/http';
import { withTimeout } from '../../shared/api/session';
import { isTodayStart } from './entry';

type Key = 'badge' | 'stages' | 'routine' | 'reflection' | 'week' | 'targets' | 'jobs' | 'files';
export type Reader = <T>(key: Key, signal: AbortSignal, independent: () => Promise<T>,
  date?: string, actor?: string) => Promise<T>;
type Payload = Record<Key, unknown> & { viewer: string; date: string };
export const OpeningPanels = createContext<Reader>((_, __, read) => read());
export const useOpeningPanels = () => useContext(OpeningPanels);
export class OpeningInterrupted extends Error {}
const seoulDay = () => Math.floor((Date.now() + 9 * 3_600_000) / 86_400_000);

function matches(key: Key, value: unknown, viewer: string, date: string) {
  if (key === 'jobs' || key === 'targets') return Array.isArray(value);
  if (!value || typeof value !== 'object') return false;
  const data = value as Record<string, unknown>;
  switch (key) {
    case 'badge': return data.viewer === viewer && Number.isSafeInteger(data.notices)
      && Number.isSafeInteger(data.interactions);
    case 'stages': case 'files': return Array.isArray(data.items);
    case 'routine': return data.date === date && Array.isArray(data.entries) && Array.isArray(data.templates);
    case 'reflection': return Array.isArray(data.candidates) && 'reflection' in data;
    case 'week': return Array.isArray(data.days);
  }
}

// One opening per session hook, never a module or browser cache. A fast badge
// read may finish before the lazy Today chunk mounts its other consumers.
export function createOpeningPanels() {
  let opening: ReturnType<typeof start> | undefined;
  let awaitingAccount = false;
  function close() {
    opening?.dispose();
    opening = undefined;
  }
  function start(viewer: string, date: string, until: number) {
    const day = seoulDay();
    const controller = new AbortController();
    const used = new Set<Key>();
    let readers = 0;
    let request: Promise<Payload | null> | undefined;
    const expire = window.setTimeout(() => { if (!readers) close(); }, Math.max(0, until - performance.now()));
    const current = () => !controller.signal.aborted && isTodayStart() && day === seoulDay();
    async function load() {
      try {
        const result = await withTimeout(controller.signal, 20_000, signal =>
          readTeamJson<Payload>('/api/today/panels?date=' + date, signal, viewer));
        if (result?.viewer !== viewer || result.date !== date || !matches('badge', result.badge, viewer, date))
          throw new TeamApiError(403, 'FORBIDDEN');
        return result;
      } catch (error) {
        // A badge can receive a 401 before the lazy Today panels even mount.
        // Disposing the failed batch must not enable individual reads during recheck.
        if (!controller.signal.aborted && error instanceof TeamApiError && error.status === 401)
          awaitingAccount = true;
        if (error instanceof TeamApiError && (error.status === 404 || error.status >= 500)) return null;
        throw error;
      }
    }
    const read: Reader = async <T>(key: Key, signal: AbortSignal, independent: () => Promise<T>,
        selected?: string, actor?: string) => {
      signal.throwIfAborted();
      if (!current() || performance.now() >= until || used.has(key)
          || (actor !== undefined && actor !== viewer) || (selected !== undefined && selected !== date))
        return independent();
      used.add(key);
      readers++;
      let cancel: () => void;
      const cancelled = new Promise<never>((_, reject) => {
        cancel = () => reject(signal.reason);
        signal.addEventListener('abort', cancel, { once: true });
      });
      try {
        const result = await Promise.race([request ??= load(), cancelled]);
        signal.throwIfAborted();
        controller.signal.throwIfAborted();
        if (!current()) throw new Error('Today changed');
        if (!result) return independent();
        if (!matches(key, result[key], viewer, date)) throw new Error('Invalid today panel');
        return result[key] as T;
      } catch (error) {
        if (controller.signal.aborted && !signal.aborted) throw new OpeningInterrupted();
        throw error;
      } finally {
        signal.removeEventListener('abort', cancel!);
        if (--readers === 0 && !controller.signal.aborted
            && (signal.aborted || used.size === 8 || performance.now() >= until)) close();
      }
    };
    return { read, dispose: () => { window.clearTimeout(expire); controller.abort(); } };
  }
  const read: Reader = (key, signal, independent, date, actor) => {
    if (awaitingAccount) return Promise.reject(new OpeningInterrupted());
    return opening ? opening.read(key, signal, independent, date, actor) : independent();
  };
  function confirmAccount() {
    const interrupted = awaitingAccount;
    awaitingAccount = false;
    return interrupted;
  }
  return { read, close, confirmAccount, needsConfirmation: () => awaitingAccount,
    open(viewer: string, date: string, until: number) {
    close();
    if (isTodayStart() && !document.hidden && matchMedia('(min-width:641px)').matches)
      opening = start(viewer, date, until);
  } };
}
