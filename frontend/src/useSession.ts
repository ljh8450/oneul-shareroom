import { useCallback, useEffect, useRef, useState } from 'react';
import { endSession, readAccount } from './session';
import type { Account } from './session';

type SignedOutReason = 'signed-out' | 'expired' | 'login-failed';

type SessionState =
  | { kind: 'checking' | 'unavailable'; account?: Account }
  | { kind: 'signing-out' }
  | { kind: 'signed-in'; account: Account; logoutFailed: boolean }
  | { kind: 'signed-out'; reason?: SignedOutReason };

const signedInMarker = 'shareroom:has-session';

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
  const request = useRef<AbortController | null>(null);
  const signedIn = useRef(hadSession());
  const endingSession = useRef(false);

  const refresh = useCallback(async (logoutFailed = false) => {
    if (endingSession.current) return;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setState(previous => ({
      kind: 'checking',
      account: 'account' in previous ? previous.account : undefined,
    }));
    try {
      const account = await readAccount(controller.signal);
      if (controller.signal.aborted) return;
      const loginFailed = consumeLoginError();
      if (account) {
        signedIn.current = true;
        rememberSession(true);
        setState({ kind: 'signed-in', account, logoutFailed });
      } else {
        const reason = loginFailed ? 'login-failed' : signedIn.current ? 'expired' : undefined;
        signedIn.current = false;
        rememberSession(false);
        setState({ kind: 'signed-out', reason });
      }
    } catch {
      if (!controller.signal.aborted) {
        setState(previous => ({
          kind: 'unavailable',
          account: previous.kind === 'checking' ? previous.account : undefined,
        }));
      }
    }
  }, []);

  useEffect(() => {
    void refresh();
    function onVisibilityChange() {
      if (document.visibilityState === 'visible') void refresh();
    }
    function onPageShow(event: PageTransitionEvent) {
      if (event.persisted) void refresh();
    }
    document.addEventListener('visibilitychange', onVisibilityChange);
    window.addEventListener('pageshow', onPageShow);
    return () => {
      request.current?.abort();
      document.removeEventListener('visibilitychange', onVisibilityChange);
      window.removeEventListener('pageshow', onPageShow);
    };
  }, [refresh]);

  async function signOut() {
    if (endingSession.current) return false;
    endingSession.current = true;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setState({ kind: 'signing-out' });
    try {
      const reason = await endSession(controller.signal);
      if (controller.signal.aborted) return false;
      signedIn.current = false;
      rememberSession(false);
      setState({ kind: 'signed-out', reason });
      return true;
    } catch {
      endingSession.current = false;
      if (!controller.signal.aborted) void refresh(true);
      return false;
    } finally {
      endingSession.current = false;
    }
  }

  return { state, refresh, signOut };
}
