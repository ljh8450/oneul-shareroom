import { useEffect, useEffectEvent, useRef, useState } from 'react';
import type { CatalogPage } from '../../shared/api/useCatalog';
import type { roomHistory } from './roomHistory';
import { registerLiveBadge } from './liveBadge';

type Item = { id: string; sequence: number; mine: boolean; name: string; body: string; createdAt: string;
  invitationStatus?: string | null };

// Only a currently visible, HTTP-authorized room may subscribe. All writes still use the
// authenticated HTTP path with CSRF, expected account, and the original idempotency key.
export function useChatSocket<T extends Item>(path: string, accountId: string, enabled: boolean, checking: boolean,
    history: ReturnType<typeof roomHistory<T>> | undefined, replace: (page: CatalogPage<T>) => void,
    reconcile: () => void, checkSession: () => void) {
  const [healthy, setHealthy] = useState(false);
  const echoes = useRef(new Map<string, number>());
  const pending = useRef<Array<{ item: T; previous: number }> | null>([]);
  const publish = useEffectEvent(replace);
  const reload = useEffectEvent(reconcile);
  const verify = useEffectEvent(checkSession);
  const receiveItem = useEffectEvent((item: T, previous: number) => {
    if (checking) {
      // Do not invalidate useCatalog's in-flight version on every frame. If the queue
      // overflows, request one authoritative page as soon as the outstanding read ends.
      if (pending.current && pending.current.length >= 64) pending.current = null;
      pending.current?.push({ item, previous });
      return true;
    }
    const page = history?.push(item, previous);
    if (!page) return false;
    publish(page);
    return true;
  });
  useEffect(() => {
    if (checking || !enabled || !history) return;
    const buffered = pending.current;
    pending.current = [];
    if (!buffered) return reload();
    let page: CatalogPage<T> | null = null;
    for (const { item, previous } of buffered.sort((a, b) => a.item.sequence - b.item.sequence)) {
      page = history.push(item, previous);
      if (!page) return reload();
    }
    if (page) publish(page);
  }, [checking, enabled, history]);

  useEffect(() => {
    if (!history || !enabled || typeof WebSocket !== 'function') return;
    const room = history;
    const waiting = echoes.current;
    let connection: WebSocket | undefined;
    let badge: ReturnType<typeof registerLiveBadge> | undefined;
    let ready = false;
    let failures = 0;
    let watchdog: number | undefined;
    let retry: number | undefined;
    let gap: number | undefined;

    function disconnect() {
      badge?.stop();
      badge = undefined;
      clearTimeout(watchdog);
      clearTimeout(retry);
      clearTimeout(gap);
      gap = undefined;
      waiting.forEach(timer => clearTimeout(timer));
      waiting.clear();
      pending.current = [];
      const old = connection;
      connection = undefined;
      old?.close();
      ready = false;
      room.setLive(false);
      setHealthy(false);
    }

    function failed() {
      const wasReady = ready;
      disconnect();
      if (document.hidden) return;
      if (wasReady) reload();
      const delay = Math.min(60_000, 2000 * 2 ** Math.min(failures++, 5));
      retry = window.setTimeout(connect, delay + Math.random() * 1000);
    }

    function refreshSoon() {
      if (gap !== undefined) return;
      gap = window.setTimeout(() => {
        gap = undefined;
        if (!document.hidden) reload();
      }, 80);
    }

    function receive(data: unknown) {
      if (typeof data !== 'string') return failed();
      if (ready && data === '.') return;
      let frame;
      try { frame = JSON.parse(data); } catch { return failed(); }
      if (!ready) {
        if (frame?.type !== 'ready') return failed();
        if (frame.viewer !== accountId) {
          disconnect();
          verify();
          return;
        }
        failures = 0;
        ready = true;
        if (frame.badge === true && connection) badge = registerLiveBadge(accountId, connection);
        room.setLive(true);
        setHealthy(true);
        reload(); // close the race between HTTP history and subscription, also on reconnect
        return;
      }
      if (frame?.type === 'badge' && badge) return badge.receive(frame);
      if (frame?.type === 'refresh') return refreshSoon();
      const item: T = frame?.message;
      if (frame?.type !== 'message' || !item || typeof item.id !== 'string' || !Number.isSafeInteger(item.sequence)
          || !Number.isSafeInteger(frame.previous) || item.sequence <= frame.previous || frame.previous < 0
          || typeof item.mine !== 'boolean' || typeof item.name !== 'string' || typeof item.body !== 'string'
          || !Number.isFinite(Date.parse(item.createdAt))) return failed();
      if (!receiveItem(item, frame.previous)) return refreshSoon();
      clearTimeout(waiting.get(item.id));
      waiting.delete(item.id);
    }

    function connect() {
      if (document.hidden || connection) return;
      const url = new URL(path + '/live', location.origin);
      url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
      let socket: WebSocket;
      try { socket = new WebSocket(url); } catch { return failed(); }
      connection = socket;
      watchdog = window.setTimeout(failed, 10_000);
      socket.onmessage = event => {
        if (connection !== socket || document.hidden) return;
        clearTimeout(watchdog);
        watchdog = window.setTimeout(failed, 95_000);
        receive(event.data);
      };
      socket.onclose = socket.onerror = () => {
        if (connection === socket) failed();
      };
    }

    const visibility = () => document.hidden ? disconnect() : connect();
    document.addEventListener('visibilitychange', visibility);
    connect();
    return () => {
      document.removeEventListener('visibilitychange', visibility);
      disconnect();
    };
  }, [path, accountId, history, enabled]);

  function sent(id: string | null) {
    if (!id || !history || !healthy) return reconcile();
    if (history.has(item => item.id === id) || pending.current?.some(frame => frame.item.id === id)) return;
    clearTimeout(echoes.current.get(id));
    echoes.current.set(id, window.setTimeout(() => {
      echoes.current.delete(id);
      if (!document.hidden && !history.has(item => item.id === id)) reconcile();
    }, 1500));
  }

  return { healthy, sent };
}
