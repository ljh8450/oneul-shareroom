// One locally negotiated video track enters the existing room peer. Session cookies stay in Chrome.
let port: MessagePort | undefined;
const listeners = new Set<() => void>();
let active: AndroidScreen | undefined;
export function hasAndroidScreen() { return !!port; }
export function observeAndroidScreen(listener: () => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

function receive(message: unknown) {
  if (typeof message !== 'string') return;
  if (message === 'shareroom-capture-v1') { port?.postMessage('ready'); return; }
  try {
    const data = JSON.parse(message);
    if (active && active.id === data.id) active.receive(data.type, data.value);
  } catch { /* Ignore unrelated channel traffic. */ }
}
window.addEventListener('message', event => {
  // Chrome transfers a port in an empty, browser-generated event after Digital Asset Links validation.
  if (!event.isTrusted || event.source !== null || event.origin !== 'android-app://' + location.hostname
      || event.data !== '' || event.ports.length !== 1) return;
  const incoming = event.ports[0];
  incoming.onmessage = message => {
    if (port !== incoming) {
      if (message.data !== 'shareroom-capture-v1') return;
      active?.finish('앱 연결이 바뀌었어요. 다시 공유해 주세요.');
      port?.close();
      port = incoming;
      for (const listener of listeners) listener();
    }
    receive(message.data);
  };
});

export class AndroidScreen {
  readonly id = crypto.randomUUID();
  readonly href = 'intent://choose/' + this.id + '#Intent;scheme=shareroom-capture;package=com.oneul.shareroom.mobile;end';
  private pc?: RTCPeerConnection;
  private timeout?: number;
  private closed = false;
  constructor(private ready: () => void, private track: (stream: MediaStream) => void,
      private ended: (reason: string) => void) {}
  private send(type: string, value = '') { port?.postMessage(JSON.stringify({ type, id: this.id, value })); }
  start(grant: string, receivers: string[]) {
    if (!port || active) throw new Error('Android 앱에서 회차를 다시 열어 주세요.');
    active = this;
    this.timeout = window.setTimeout(() => this.finish('앱 선택 시간이 지났어요. 다시 공유해 주세요.'), 60000);
    this.send('reserve', JSON.stringify({ grant, receivers }));
  }
  renew(receivers: string[]) { if (!this.closed) this.send('lease', JSON.stringify(receivers)); }
  receive(type: string, value: string) {
    if (type === 'reserved') this.ready();
    if (type === 'ended') this.finish(value);
    if (type === 'offer' && !this.pc) void this.connect(value).catch(() => this.finish('앱 영상 연결이 끊겼어요. 다시 공유해 주세요.'));
  }
  private async connect(sdp: string) {
    const pc = new RTCPeerConnection({ iceServers: [] });
    this.pc = pc;
    pc.onconnectionstatechange = () => {
      if (pc.connectionState === 'failed') this.finish('앱 영상 연결이 끊겼어요. 다시 공유해 주세요.');
    };
    pc.ontrack = event => {
      if (this.closed || event.track.kind !== 'video') return;
      window.clearTimeout(this.timeout);
      this.track(new MediaStream([event.track]));
    };
    await pc.setRemoteDescription({ type: 'offer', sdp });
    if (this.closed) return;
    await pc.setLocalDescription(await pc.createAnswer());
    if (this.closed) return;
    if (pc.iceGatheringState !== 'complete') await new Promise<void>(resolve => {
      const done = () => { window.clearTimeout(timer); pc.removeEventListener('icegatheringstatechange', change); resolve(); };
      const change = () => { if (pc.iceGatheringState === 'complete') done(); };
      const timer = window.setTimeout(done, 2500);
      pc.addEventListener('icegatheringstatechange', change);
    });
    if (!this.closed) this.send('answer', pc.localDescription!.sdp);
  }
  finish(reason: string) {
    if (this.closed) return;
    this.close();
    this.ended(reason);
  }
  close() {
    if (this.closed) return;
    this.closed = true;
    window.clearTimeout(this.timeout);
    if (active === this) { this.send('stop'); active = undefined; }
    this.pc?.close();
  }
}
