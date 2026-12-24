import { createContext, useContext, useEffect, useRef, useState } from 'react';
import { TeamApiError } from './http';

type Result<T> =
  | { kind: 'loading' }
  | { kind: 'ready'; data: T; refreshFailure?: { error: unknown } }
  | { kind: 'error'; error: unknown };

export const WorkspaceRefresh = createContext({ workspaceRevision: 0, checkingSession: false, navigating: false });

// Only for a destination's first read-only queries. Start alongside /api/me, but
// publish nothing until the same account's workspace becomes active. A different
// account remounts the workspace, and a failed check discards the provisional read.
export function usePageQuery<T>(read: (signal: AbortSignal) => Promise<T>, active: boolean, checkSession: () => void,
    keepReadyOnRefresh = false, dataRevision = 0) {
  const { navigating } = useContext(WorkspaceRefresh);
  // Keep existing drafts through a connection failure on an already verified page.
  // An interrupted navigation has no such content to restore on retry.
  const [verified, setVerified] = useState(active);
  const enabled = active || navigating;
  if (enabled && verified !== active) setVerified(active);
  const query = useTeamQuery(read, enabled, checkSession, keepReadyOnRefresh && (enabled || verified), dataRevision);
  return navigating || (!active && !verified)
    ? { ...query, result: { kind: 'loading' as const }, checking: true, loading: true } : query;
}

export function useTeamQuery<T>(read: (signal: AbortSignal) => Promise<T>, active: boolean, checkSession: () => void,
    keepReadyOnRefresh = false, dataRevision = 0) {
  const [result, setResult] = useState<Result<T>>({ kind: 'loading' });
  const [checking, setChecking] = useState(true);
  const [blocking, setBlocking] = useState(true);
  const [revision, setRevision] = useState(0);
  const { workspaceRevision, checkingSession } = useContext(WorkspaceRefresh);
  const writeRevision = useRef(0);
  const previous = useRef<{ read: typeof read; active: boolean; revision: number; workspaceRevision: number; dataRevision: number }>(null);
  useEffect(() => {
    const background = previous.current?.read === read && previous.current.active === active
      && previous.current.revision === revision
      && (previous.current.workspaceRevision !== workspaceRevision || previous.current.dataRevision !== dataRevision);
    previous.current = { read, active, revision, workspaceRevision, dataRevision };
    setChecking(true);
    setBlocking(!background);
    if (!background && !keepReadyOnRefresh) setResult({ kind: 'loading' });
    if (!active) {
      return;
    }
    const controller = new AbortController();
    async function readLatest() {
      let version;
      let data;
      do {
        version = writeRevision.current;
        data = await read(controller.signal);
      } while (!controller.signal.aborted && version !== writeRevision.current);
      return data;
    }
    void readLatest().then(data => {
      if (controller.signal.aborted) return;
      setResult({ kind: 'ready', data });
      setChecking(false);
    }).catch((error: unknown) => {
      if (controller.signal.aborted) return;
      const recoverable = !(error instanceof TeamApiError) || error.status >= 500 || [408, 429].includes(error.status);
      setResult(previous => keepReadyOnRefresh && recoverable && previous.kind === 'ready'
        ? { ...previous, refreshFailure: { error } }
        : { kind: 'error', error });
      setChecking(false);
      if (error instanceof TeamApiError && error.status === 401) checkSession();
    });
    return () => controller.abort();
  }, [read, active, revision, checkSession, keepReadyOnRefresh, workspaceRevision, dataRevision]);

  function reload() {
    setRevision(value => value + 1);
  }

  function update(change: (data: T) => T) {
    writeRevision.current++;
    setResult(previous => previous.kind === 'ready' ? { ...previous, data: change(previous.data) } : previous);
  }

  const pendingRefresh = previous.current !== null
    && (previous.current.workspaceRevision !== workspaceRevision || previous.current.dataRevision !== dataRevision);
  return { result, checking: checking || checkingSession || pendingRefresh, loading: checking && blocking, reload, update };
}

export function useTeamAction(checkSession: () => void) {
  const inFlight = useRef<AbortController | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  useEffect(() => () => inFlight.current?.abort(), []);

  async function run(action: (signal: AbortSignal) => Promise<void>) {
    if (inFlight.current) return;
    const controller = new AbortController();
    inFlight.current = controller;
    setBusy(true);
    setError(null);
    try {
      await action(controller.signal);
    } catch (failure) {
      if (!controller.signal.aborted) {
        setError(failure);
        if (failure instanceof TeamApiError && failure.status === 401) checkSession();
      }
    } finally {
      inFlight.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return { run, busy, error, setError };
}
