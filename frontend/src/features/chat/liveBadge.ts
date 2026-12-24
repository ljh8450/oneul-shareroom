// A visible room can answer one push-triggered count request at a time.
// Never store a count or re-use a result for another request or connection.
type Request = { result: Promise<number | null>; current: () => boolean };
type Source = { viewer: string; request: () => Request | null };
const sources = new Set<Source>();

export function requestLiveBadge(viewer: string) {
  if (sources.size !== 1 || document.hidden || !navigator.onLine) return null;
  const [source] = sources;
  return source.viewer === viewer ? source.request() : null;
}

export function registerLiveBadge(viewer: string, socket: WebSocket) {
  let sequence = 0;
  let sentAt = -Infinity;
  let pending: ((value: number | null) => void) | undefined;
  let timer: number | undefined;
  const source = {viewer, request};
  sources.add(source);

  function current() {
    return sources.size === 1 && sources.has(source) && socket.readyState === WebSocket.OPEN &&
      !document.hidden && navigator.onLine;
  }
  function finish(count: number | null) {
    window.clearTimeout(timer);
    const resolve = pending;
    pending = undefined;
    resolve?.(count);
  }
  function stop() {
    sources.delete(source);
    finish(null);
  }
  function request(): Request | null {
    const now = performance.now();
    if (!current() || pending || socket.bufferedAmount || now - sentAt < 350 || sequence >= 2_147_483_647)
      return null;
    sentAt = now;
    const result = new Promise<number | null>(resolve => {
      pending = resolve;
      timer = window.setTimeout(stop, 1500);
      try { socket.send('badge:' + ++sequence); } catch { stop(); }
    });
    return {result,current};
  }
  function receive(frame: {seq?: unknown; count?: unknown}) {
    if (!pending) return; // Late or duplicate. Never publish an unsolicited count.
    if (!current() || performance.now() - sentAt >= 1500 || frame.seq !== sequence ||
        typeof frame.count !== 'number' || !Number.isSafeInteger(frame.count) || frame.count < 0) {
      // An uncertain sequence disables this optional capability until reconnect.
      // Chat delivery can continue on the same socket.
      stop();
      return;
    }
    finish(frame.count);
  }
  return {receive,stop};
}
