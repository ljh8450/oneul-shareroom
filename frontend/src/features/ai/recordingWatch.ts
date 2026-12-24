export type RecordingCheck = {
  epoch: string;
  last: number;
  stop: () => void;
};

// Each recorder owns a single socket. Only an unsupported upgrade before OPEN
// can fall back to HTTP. Never switch transports to rescue an unanswered check.
export function recordingWatch(path: string, viewer: string, epoch: string,
    http: () => Promise<string>, revoke: () => void) {
  let socket: WebSocket | undefined;
  let opened = false, ready = false, ended = false, sequence = 0;
  let pending: { confirm: () => void; reject: () => void } | undefined;
  let timer: number | undefined;

  function close() {
    if (ended) return;
    ended = true;
    window.clearTimeout(timer);
    pending?.reject();
    pending = undefined;
    socket?.close();
  }
  function fail() {
    if (ended) return;
    close();
    revoke();
  }
  if (/^[0-9a-f]{32}$/.test(epoch) && typeof WebSocket !== 'undefined') {
    const url = new URL(path + '/watch',location.origin);
    if (url.origin !== location.origin) throw Error('Unexpected recording origin');
    url.protocol = location.protocol==='https:' ? 'wss:' : 'ws:';
    try { socket = new WebSocket(url.href); } catch { /* unsupported upgrade */ }
  }
  if (socket) {
    const ws = socket;
    ws.onopen = () => { opened = true; };
    ws.onerror = () => { if (opened) fail(); };
    ws.onclose = event => {
      if (ended) return;
      if (!opened && event.code===1006 && !pending) socket = undefined;
      else fail();
    };
    ws.onmessage = event => {
      if (ended) return;
      if (!opened || socket!==ws) return fail();
      if (!ready && event.data==='ready:'+viewer) { ready = true; return; }
      if (!ready || !pending || event.data!=='ok:'+sequence) return fail();
      pending.confirm();
    };
  }

  function check() {
    if (ended || pending || sequence>=60 || (socket && (!ready || socket.readyState!==WebSocket.OPEN)))
      return Promise.reject(new Error('Recording check unavailable'));
    sequence++;
    const deadline = performance.now()+900;
    return new Promise<void>((resolve,reject) => {
      const confirm = () => {
        if (ended || pending?.confirm!==confirm) return;
        if (performance.now()>=deadline) return fail();
        window.clearTimeout(timer);
        pending=undefined;
        resolve();
      };
      pending = {confirm,reject};
      timer = window.setTimeout(fail,900);
      if (socket) socket.send(sequence+':'+epoch);
      else void http().then(current => current===epoch ? confirm() : fail(),fail);
    });
  }
  return {check,close};
}
