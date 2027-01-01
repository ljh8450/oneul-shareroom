import { useCallback, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { endSession } from './session';
import { readAccount, withTimeout } from '../../shared/api/session';
import type { Account } from '../../shared/api/session';
import { friendsPath } from '../../teamEntry';
import { readFriendEntry, startFriendPress, type FriendList } from '../chat/friendEntry';
import { isTodayStart, openingDay } from '../today/entry';
import { createOpeningPanels } from '../today/openingPanels';
import type { Team } from '../team/teamApi';

type SignedOutReason = 'signed-out' | 'expired' | 'login-failed' | 'account-deleted';
type OpeningTeams = {viewer: string; items: Team[]; until: number};

type SessionState =
  | { kind: 'checking' | 'unavailable'; account?: Account; logoutFailed?: boolean; navigating?: boolean; loadingFriends?: boolean }
  | { kind: 'signing-out' }
  | { kind: 'signed-in'; account: Account; logoutFailed: boolean }
  | { kind: 'signed-out'; reason?: SignedOutReason };

const signedInMarker = 'shareroom:has-session';
const loginAttemptMarker = 'shareroom:login-attempt';
const sessionChangeMarker = 'shareroom:session-changed';

export function rememberLoginAttempt() {
  try {
    sessionStorage.setItem(loginAttemptMarker, '1');
  } catch {
    // Session verification still works when browser storage is unavailable.
  }
}

function consumeLoginAttempt() {
  try {
    const attempted = sessionStorage.getItem(loginAttemptMarker) === '1';
    sessionStorage.removeItem(loginAttemptMarker);
    return attempted;
  } catch {
    return false;
  }
}

function notifySessionChange() {
  try {
    localStorage.setItem(sessionChangeMarker, crypto.randomUUID());
  } catch {
    // Only a change signal is shared. Account data stays in memory.
  }
}

export function hadSession() {
  try {
    return sessionStorage.getItem(signedInMarker) === '1';
  } catch {
    return false;
  }
}

function rememberSession(present: boolean) {
  try {
    if (present) sessionStorage.setItem(signedInMarker, '1');
    else sessionStorage.removeItem(signedInMarker);
  } catch {
    // Session storage is only used to recognize an expired session after reload.
  }
}

function consumeLoginError() {
  const url = new URL(window.location.href);
  if (url.searchParams.get('login') !== 'failed') return false;
  url.searchParams.delete('login');
  window.history.replaceState(window.history.state, '', url);
  return true;
}

export function useSession(initialGuest = false) {
  const [panels] = useState(createOpeningPanels);
  const [state, setState] = useState<SessionState>({ kind: initialGuest ? 'signed-out' : 'checking' });
  const [workspaceRevision, setWorkspaceRevision] = useState(0);
  const [checkingSession, setCheckingSession] = useState(false);
  const request = useRef<AbortController | null>(null);
  const signedIn = useRef(hadSession());
  const unconfirmedLogout = useRef<string | null>(null);
  const endingSession = useRef(false);
  const press = useRef<ReturnType<typeof startFriendPress> | undefined>(undefined);
  const cancelPress = useCallback(() => {
    press.current?.controller.abort();
    press.current = undefined;
  }, []);
  const prepareFriends = useCallback((link: HTMLAnchorElement) => {
    cancelPress();
    if (request.current || endingSession.current || document.hidden) return;
    const pending = press.current = startFriendPress(link);
    window.setTimeout(() => {
      if (press.current === pending) cancelPress();
    }, 700);
  }, [cancelPress]);
  // A single handoff to the mounted page. Never retain the roster in the
  // account object, browser storage or a cache shared between navigations.
  const initialFriends = useRef<FriendList | undefined>(undefined);
  const takeFriends = useCallback((id: string) => {
    const data = initialFriends.current;
    initialFriends.current = undefined;
    return data?.viewer === id ? data : undefined;
  }, []);

  const initialDay = useRef<ReturnType<typeof openingDay> | undefined>(undefined);
  const initialTeams = useRef<OpeningTeams | undefined>(undefined);
  const takeTeams = useCallback((id: string) => {
    const data = initialTeams.current;
    initialTeams.current = undefined;
    return data?.viewer === id && location.pathname === '/teams' && performance.now() < data.until
      ? { items: data.items } : undefined;
  }, []);
  const takeToday = useCallback((id: string) => {
    const data = initialDay.current;
    initialDay.current = undefined;
    return data?.viewer === id && isTodayStart() && performance.now() < data.until ? data.day : undefined;
  }, []);

  // A new day subview fetches its own data. Do not restart every mounted
  // panel on rapid switches. Identity, visibility and denial checks still run.
  const validatedAt = useRef(0);
  const refresh = useCallback(async ({ background = false, navigation = false, hasPreview = false,
      opening = false, fromWorkspace = false, daySwitch = false } = {}) => {
    // All panels can see the same denial. Let the first recheck finish. Explicit
    // account switches and navigations still supersede the pending request.
    if (endingSession.current || (request.current && (background || (fromWorkspace && panels.needsConfirmation())))) return;
    let combined = !background && !hasPreview && location.pathname === friendsPath;
    const pending = press.current;
    const usePress = pending?.clicked && combined && navigation && !location.hash && performance.now() < pending.expires;
    let prepared = usePress ? pending.result : undefined;
    if (usePress) press.current = undefined;
    else cancelPress();
    request.current?.abort();
    const controller = usePress ? pending.controller : new AbortController();
    request.current = controller;
    initialFriends.current = undefined;
    panels.close();
    initialDay.current = undefined;
    initialTeams.current = undefined;
    setCheckingSession(background);
    if (!background) {
      setState(previous => ({
        kind: 'checking',
        loadingFriends: combined,
        navigating: navigation && (previous.kind === 'signed-in' || (previous.kind === 'checking' && previous.navigating)),
        account: 'account' in previous ? previous.account : undefined,
      }));
    }
    try {
      let friends: FriendList | undefined;
      let day: ReturnType<typeof openingDay> | undefined;
      let teams: OpeningTeams | undefined;
      let supportsPanels = false;
      const read = () => withTimeout(controller.signal, 20000, async signal => {
        if (combined) {
          const result = prepared;
          prepared = undefined; // A 401 retry always needs a fresh session read.
          const entry = await (result ?? readFriendEntry(signal));
          if (entry === null) return null;
          if (entry) {
            friends = entry.friends;
            return entry.account;
          }
          if (signal.aborted) throw new DOMException('Cancelled', 'AbortError');
          combined = false;
          // Let the page start its original /friends request alongside /me.
          setState(prev => prev.kind === 'checking' ? { ...prev, loadingFriends: false } : prev);
        }
        return readAccount(signal, opening && isTodayStart() ? (account, value, supported) => {
          day = openingDay(account, value);
          supportsPanels = supported;
        } : undefined, opening && location.pathname === '/teams' ? (account, items) => {
          if (!Array.isArray(items) || !items.every(item => typeof item?.id === 'string' && item.id &&
            typeof item.name === 'string' && ['LEADER', 'MEMBER'].includes(item.role))) {
            throw new Error('Invalid teams entry.');
          }
          teams = { viewer: account.id, items, until: performance.now() + 5000 };
        } : undefined);
      });
      // A suspended request can fail while the device is restoring connectivity.
      // Recheck once without caching credentials or restoring an unverified account.
      let account: Account | null;
      try {
        account = await read();
      } catch (error) {
        if (!background || controller.signal.aborted || !signedIn.current) throw error;
        await new Promise(resolve => window.setTimeout(resolve, 650));
        if (controller.signal.aborted) return;
        account = await read();
      }
      if (!account && signedIn.current && !controller.signal.aborted) {
        setState(previous => ({ kind:'checking',account:'account' in previous ? previous.account : undefined }));
        await new Promise(resolve => window.setTimeout(resolve, 350));
        if (controller.signal.aborted) return;
        account = await read();
      }
      if (controller.signal.aborted) return;
      const loginFailed = consumeLoginError();
      const loginAttempt = consumeLoginAttempt();
      if (account) {
        const interrupted = panels.confirmAccount();
        if (unconfirmedLogout.current !== account.id || loginAttempt) unconfirmedLogout.current = null;
        const logoutFailed = unconfirmedLogout.current === account.id;
        signedIn.current = true;
        initialFriends.current = friends;
        initialDay.current = day;
        initialTeams.current = teams;
        if (supportsPanels && day?.viewer === account.id && account.today === day.day.date)
          panels.open(account.id, account.today, day.until);
        rememberSession(true);
        setState({ kind: 'signed-in', account, logoutFailed });
        const now = performance.now();
        if (!daySwitch || interrupted || !validatedAt.current || now - validatedAt.current >= 15000) {
          validatedAt.current = now;
          if (background || interrupted) setWorkspaceRevision(value => value + 1);
        }
        if (loginAttempt) notifySessionChange();
      } else {
        unconfirmedLogout.current = null;
        const reason = loginFailed ? 'login-failed' : signedIn.current ? 'expired' : undefined;
        signedIn.current = false;
        rememberSession(false);
        setState(previous => background && previous.kind === 'signed-out' && !reason
          ? previous : { kind: 'signed-out', reason });
      }
    } catch {
      if (!controller.signal.aborted) {
        setState(previous => ({
          kind: 'unavailable', logoutFailed: !!unconfirmedLogout.current, account: 'account' in previous ? previous.account : undefined,
        }));
      }
    } finally {
      if (request.current === controller) {
        request.current = null;
        setCheckingSession(false);
      }
    }
  }, [cancelPress, panels]);

  useEffect(() => {
    void refresh({ opening: true, background: initialGuest });
    function onVisibilityChange() {
      panels.close();
      cancelPress();
      initialDay.current = undefined;
      initialTeams.current = undefined;
      if (document.visibilityState === 'visible') void refresh({ background: true });
    }
    function onPageShow(event: PageTransitionEvent) {
      if (event.persisted) void refresh({ background: true });
    }
    function onSessionChange(event: StorageEvent) {
      // An explicit cross-tab account change must hide the previous view
      // before the next paint, even if the session request is slow.
      if (event.key === sessionChangeMarker) flushSync(() => { void refresh(); });
    }
    document.addEventListener('visibilitychange', onVisibilityChange);
    window.addEventListener('pointercancel', cancelPress, true);
    window.addEventListener('pagehide', cancelPress);
    window.addEventListener('pageshow', onPageShow);
    window.addEventListener('storage', onSessionChange);
    return () => {
      cancelPress();
      panels.close();
      request.current?.abort();
      document.removeEventListener('visibilitychange', onVisibilityChange);
      window.removeEventListener('pointercancel', cancelPress, true);
      window.removeEventListener('pagehide', cancelPress);
      window.removeEventListener('pageshow', onPageShow);
      window.removeEventListener('storage', onSessionChange);
    };
  }, [refresh, cancelPress, panels, initialGuest]);

  useEffect(() => {
    if (state.kind !== 'unavailable') return;
    const retry = () => { void refresh(); };
    window.addEventListener('online', retry);
    return () => window.removeEventListener('online', retry);
  }, [refresh, state.kind]);

  async function signOut(accountId: string, subscriptionId?: string) {
    if (endingSession.current) return false;
    endingSession.current = true;
    panels.close();
    cancelPress();
    initialFriends.current = undefined;
    initialDay.current = undefined;
    initialTeams.current = undefined;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setCheckingSession(false);
    setState({ kind: 'signing-out' });
    try {
      const reason = await endSession(controller.signal, accountId, subscriptionId);
      if (controller.signal.aborted) return false;
      finishSession(reason);
      return true;
    } catch {
      endingSession.current = false;
      if (!controller.signal.aborted) {
        unconfirmedLogout.current = accountId;
        void refresh();
      }
      return false;
    } finally {
      endingSession.current = false;
      if (request.current === controller) request.current = null;
    }
  }

  function finishSession(reason: SignedOutReason) {
    panels.close();
    cancelPress();
    initialFriends.current = undefined;
    initialDay.current = undefined;
    initialTeams.current = undefined;
    unconfirmedLogout.current = null;
    request.current?.abort();
    request.current = null;
    signedIn.current = false;
    rememberSession(false);
    setCheckingSession(false);
    setState({ kind: 'signed-out', reason });
    notifySessionChange();
  }

  return { state, refresh, signOut, finishSession, workspaceRevision, checkingSession, takeFriends, prepareFriends, takeToday, takeTeams, panels };
}
