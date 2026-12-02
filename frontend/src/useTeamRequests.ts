import { useEffect, useRef, useState } from 'react';
import { TeamApiError } from './teamApi';

type Result<T> =
  | { kind: 'loading' }
  | { kind: 'ready'; data: T; refreshFailure?: { error: unknown } }
  | { kind: 'error'; error: unknown };

export function useTeamQuery<T>(read: (signal: AbortSignal) => Promise<T>, active: boolean, checkSession: () => void,
    keepReadyOnRefresh = false) {
  const [result, setResult] = useState<Result<T>>({ kind: 'loading' });
  const [checking, setChecking] = useState(true);
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    setChecking(true);
    if (!keepReadyOnRefresh) setResult({ kind: 'loading' });
    if (!active) {
      return;
    }
    const controller = new AbortController();
    void read(controller.signal).then(data => {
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
  }, [read, active, revision, checkSession, keepReadyOnRefresh]);

  function reload() {
    setRevision(value => value + 1);
  }

  function update(change: (data: T) => T) {
    setResult(previous => previous.kind === 'ready' ? { ...previous, data: change(previous.data) } : previous);
  }

  return { result, checking, reload, update };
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
