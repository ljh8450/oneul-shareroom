import { useCallback, useEffect, useRef, useState } from 'react';
import { endSession } from './session';
import { readAccount, withTimeout } from '../../shared/api/session';
import type { Account } from '../../shared/api/session';

type SignedOutReason = 'signed-out' | 'expired' | 'login-failed' | 'account-deleted';

type SessionState =
  | { kind: 'checking' | 'unavailable'; account?: Account; logoutFailed?: boolean; navigating?: boolean }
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

function hadSession() {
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

export function useSession() {
  const [state, setState] = useState<SessionState>({ kind: 'checking' });
  const [workspaceRevision, setWorkspaceRevision] = useState(0);
  const [checkingSession, setCheckingSession] = useState(false);
  const request = useRef<AbortController | null>(null);
  const signedIn = useRef(hadSession());
  const unconfirmedLogout = useRef<string | null>(null);
  const endingSession = useRef(false);

  const refresh = useCallback(async ({ background = false, navigation = false } = {}) => {
    if (endingSession.current || (background && request.current)) return;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setCheckingSession(background);
    if (!background) {
      setState(previous => ({
        kind: 'checking',
        navigating: navigation && (previous.kind === 'signed-in' || (previous.kind === 'checking' && previous.navigating)),
        account: 'account' in previous ? previous.account : undefined,
      }));
    }
    try {
      const read = () => withTimeout(controller.signal, 20000, readAccount);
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
        if (unconfirmedLogout.current !== account.id || loginAttempt) unconfirmedLogout.current = null;
        const logoutFailed = unconfirmedLogout.current === account.id;
        signedIn.current = true;
        rememberSession(true);
        setState({ kind: 'signed-in', account, logoutFailed });
        if (background) setWorkspaceRevision(value => value + 1);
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
  }, []);

  useEffect(() => {
    void refresh();
    function onVisibilityChange() {
      if (document.visibilityState === 'visible') void refresh({ background: true });
    }
    function onPageShow(event: PageTransitionEvent) {
      if (event.persisted) void refresh({ background: true });
    }
    function onSessionChange(event: StorageEvent) {
      if (event.key === sessionChangeMarker) void refresh();
    }
    document.addEventListener('visibilitychange', onVisibilityChange);
    window.addEventListener('pageshow', onPageShow);
    window.addEventListener('storage', onSessionChange);
    return () => {
      request.current?.abort();
      document.removeEventListener('visibilitychange', onVisibilityChange);
      window.removeEventListener('pageshow', onPageShow);
      window.removeEventListener('storage', onSessionChange);
    };
  }, [refresh]);

  useEffect(() => {
    if (state.kind !== 'unavailable') return;
    const retry = () => { void refresh(); };
    window.addEventListener('online', retry);
    return () => window.removeEventListener('online', retry);
  }, [refresh, state.kind]);

  async function signOut(accountId: string, subscriptionId?: string) {
    if (endingSession.current) return false;
    endingSession.current = true;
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
    unconfirmedLogout.current = null;
    request.current?.abort();
    request.current = null;
    signedIn.current = false;
    rememberSession(false);
    setCheckingSession(false);
    setState({ kind: 'signed-out', reason });
    notifySessionChange();
  }

  return { state, refresh, signOut, finishSession, workspaceRevision, checkingSession };
}
