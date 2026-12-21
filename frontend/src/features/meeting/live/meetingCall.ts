import { AndroidScreen, hasAndroidScreen } from './androidScreen';
import { TeamApiError } from '../../../shared/api/http';
import { MeetingMediaSession } from './meetingMediaSession';
import type { Description, Participant, RoomState, Source } from './meetingMediaSession';

const sources: Source[] = ['microphone', 'camera', 'screen'];
type Streams = Partial<Record<Source, MediaStream>>;
export type Remote = Participant & { streams: Streams; connection: RTCPeerConnectionState };
type Link = { pc: RTCPeerConnection; streams: Streams; slots: RTCRtpTransceiver[]; abort: AbortController; deadline?: number };
export type CallView = { joined: boolean; chooseApp?: string; peers: Remote[]; local: Streams; busy: Source[]; message: string };

export const emptyCall = (): CallView => ({ joined: false, peers: [], local: {}, busy: [], message: '' });
const labels = { microphone: '마이크', camera: '카메라', screen: '화면 공유' };
const interrupted = '연결이 끊겨 통화를 종료했어요. 네트워크를 확인한 뒤 다시 입장해 주세요.';

export function canShareScreen() {
  return hasAndroidScreen() || typeof navigator.mediaDevices?.getDisplayMedia === 'function';
}

function capture(source: Source) {
  if (source === 'screen') {
    if (!canShareScreen()) throw new Error('이 브라우저에서는 내 화면을 공유할 수 없어요.');
    return navigator.mediaDevices.getDisplayMedia({ video: true, audio: false });
  }
  if (!navigator.mediaDevices?.getUserMedia) throw new Error('HTTPS 주소와 브라우저의 장치 사용 설정을 확인해 주세요.');
  return navigator.mediaDevices.getUserMedia(source === 'camera' ? { video: true } : { audio: true });
}

function captureError(source: Source, error: unknown) {
  if (error instanceof TeamApiError && error.code === 'SCREEN_IN_USE') return '다른 참가자가 화면을 공유하고 있어요. 공유가 끝나면 다시 시도해 주세요.';
  if (error instanceof DOMException) {
    if (error.name === 'NotAllowedError') return labels[source] + ' 권한을 허용하거나 선택을 다시 시도해 주세요.';
    if (error.name === 'NotFoundError') return labels[source] + ' 장치를 찾을 수 없어요. 장치를 연결한 뒤 다시 켜 주세요.';
    return labels[source] + ' 사용이 중단됐어요. 사용 중인 앱과 장치를 확인한 뒤 다시 시도해 주세요.';
  }
  return error instanceof Error ? error.message : labels[source] + ' 연결을 확인해 주세요.';
}

function stop(stream?: MediaStream) { stream?.getTracks().forEach(track => track.stop()); }

// Each pair negotiates audio, camera and screen once. Adding a source only replaces its sender track.
export class MeetingCall {
  private id = '';
  private readonly session: MeetingMediaSession;
  private readonly abort = new AbortController();
  private readonly links = new Map<string, Link>();
  private readonly local: Streams = {};
  private readonly pending = new Set<MediaStream>();
  private readonly busy = new Set<Source>();
  private members: Participant[] = [];
  private cursor = 0;
  private timer?: number;
  private android?: AndroidScreen;
  private chooseApp?: string;
  private joined = false;
  private micSyncPending = false;
  private micPublishing = false;
  private message = '';

  constructor(room: string, actor: string, private notify: (view: CallView) => void,
      private ended: (message: string, accessChanged: boolean) => void) {
    this.session = new MeetingMediaSession(room, actor, this.abort.signal);
  }

  private show() {
    if (this.abort.signal.aborted) return;
    this.notify({ joined: this.joined, chooseApp: this.chooseApp, local: { ...this.local, microphone: this.micEnabled() ? this.local.microphone : undefined }, busy: [...this.busy], message: this.message || (this.micSyncPending ? '마이크 표시를 다시 동기화하고 있어요.' : ''),
      peers: this.members.map(peer => {
        const link = this.links.get(peer.id);
        return { ...peer, streams: { ...link?.streams }, connection: link?.pc.connectionState ?? 'new' };
      }) });
  }

  async join() {
    window.addEventListener('offline', this.disconnected);
    window.addEventListener('pagehide', this.disconnected);
    document.addEventListener('freeze', this.disconnected);
    try {
      const state = await this.session.join();
      if (this.abort.signal.aborted) return;
      this.id = state.selfId;
      this.joined = true;
      this.apply(state);
      this.schedule();
    } catch (error) { this.fail(error); }
  }

  private schedule() {
    if (this.abort.signal.aborted) return;
    this.timer = window.setTimeout(async () => {
      try {
        const state = await this.session.sync(this.id, this.cursor);
        if (this.abort.signal.aborted) return;
        this.apply(state);
        if (this.micSyncPending && !this.micPublishing) void this.syncMicrophone();
        this.schedule();
      } catch (error) { this.fail(error); }
    }, 900);
  }

  private apply(state: RoomState) {
    if (!state.peers.some(p => p.id === this.id)) { this.close('통화 입장 시간이 만료됐어요. 다시 입장해 주세요.'); return; }
    const self = state.peers.find(p => p.id === this.id);
    this.members = state.peers.filter(p => p.id !== this.id);
    for (const id of this.links.keys()) if (!this.members.some(p => p.id === id)) this.drop(id);
    if (self?.screen) this.android?.renew(this.members.map(peer => peer.id));
    for (const peer of this.members) {
      if (this.links.has(peer.id)) continue;
      const pc = new RTCPeerConnection({ ...state.ice, bundlePolicy: 'max-bundle' });
      const link: Link = { pc, streams: {}, slots: [], abort: new AbortController() };
      this.links.set(peer.id, link);
      pc.ontrack = event => {
        const index = pc.getTransceivers().indexOf(event.transceiver);
        const source = sources[index];
        if (source) link.streams[source] = new MediaStream([event.track]);
        this.show();
      };
      // A peer closing its tab can disconnect ICE just before its departure appears in the room.
      // Let the next roster refresh remove it before treating the transport as broken.
      const deadline = (ms: number) => {
        window.clearTimeout(link.deadline);
        link.deadline = window.setTimeout(() => {
          if ([...this.links.values()].some(other => other !== link && other.pc.connectionState === 'connected')) {
            this.closeLink(link);
            this.show();
          } else this.disconnected();
        }, ms);
      };
      deadline(30000);
      pc.onconnectionstatechange = () => {
        if (pc.connectionState === 'connected') window.clearTimeout(link.deadline);
        if (pc.connectionState === 'failed' || pc.connectionState === 'disconnected') deadline(2500);
        this.show();
      };
      if (this.id < peer.id) {
        link.slots = sources.map(s => pc.addTransceiver(s === 'microphone' ? 'audio' : 'video', { direction: 'sendrecv' }));
        void this.describe(peer.id, link, 'offer').catch(error => this.linkError(peer.id, link, error));
      }
    }
    for (const signal of state.signals) {
      this.cursor = Math.max(this.cursor, signal.sequence);
      const link = this.links.get(signal.sender);
      if (link && !link.abort.signal.aborted)
        void this.receive(signal, link).catch(error => this.linkError(signal.sender, link, error));
    }
    this.show();
  }

  private async receive(signal: Description, link: Link) {
    await link.pc.setRemoteDescription({ type: signal.type, sdp: signal.sdp });
    if (signal.type === 'offer' && !link.abort.signal.aborted) {
      link.slots = link.pc.getTransceivers();
      if (link.slots.length !== sources.length) throw new Error('Unexpected media tracks');
      for (const slot of link.slots) slot.direction = 'sendrecv';
      await this.describe(signal.sender, link, 'answer');
    }
  }

  private async describe(peer: string, link: Link, type: 'offer' | 'answer') {
    await Promise.all(link.slots.map((slot, i) => slot.sender.replaceTrack(this.local[sources[i]]?.getTracks()[0] ?? null)));
    const { pc } = link;
    await pc.setLocalDescription(type === 'offer' ? await pc.createOffer() : await pc.createAnswer());
    // Send a single description with gathered ICE candidates. A newer join always has a new peer ID.
    if (pc.iceGatheringState !== 'complete' && !link.abort.signal.aborted) await new Promise<void>(resolve => {
      const finish = () => {
        window.clearTimeout(timer);
        pc.removeEventListener('icegatheringstatechange', changed);
        link.abort.signal.removeEventListener('abort', finish);
        resolve();
      };
      const changed = () => { if (pc.iceGatheringState === 'complete') finish(); };
      const timer = window.setTimeout(finish, 8000);
      pc.addEventListener('icegatheringstatechange', changed);
      link.abort.signal.addEventListener('abort', finish, { once: true });
    });
    if (!link.abort.signal.aborted) await this.session.sendDescription(this.id, peer, pc.localDescription!.toJSON());
  }

  private linkError(peer: string, link: Link, error: unknown) {
    if (this.links.get(peer) !== link || link.abort.signal.aborted) return;
    if (error instanceof TeamApiError && error.status === 404) { this.drop(peer); return; }
    this.fail(error);
  }

  private drop(peer: string) {
    const link = this.links.get(peer);
    if (!link) return;
    this.links.delete(peer);
    this.closeLink(link);
  }

  private closeLink(link: Link) {
    window.clearTimeout(link.deadline);
    link.abort.abort();
    link.pc.ontrack = link.pc.onconnectionstatechange = null;
    link.pc.close();
    link.slots = [];
    link.streams = {};
  }

  private replace(source: Source, track: MediaStreamTrack | null) {
    const i = sources.indexOf(source);
    return Promise.all([...this.links.values()].map(link => link.slots[i]?.sender.replaceTrack(track).catch(error => {
      if (!link.abort.signal.aborted) throw error;
    })));
  }

  private async startAndroidScreen() {
    const grant = await this.session.startNativeScreen(this.id);
    if (this.abort.signal.aborted) return;
    const screen = new AndroidScreen(
      () => { this.chooseApp = screen.href; this.show(); },
      stream => {
        if (this.android !== screen) { stop(stream); return; }
        this.chooseApp = undefined;
        this.local.screen = stream;
        void this.replace('screen', stream.getVideoTracks()[0]).catch(error => this.fail(error));
        this.show();
      },
      reason => {
        if (this.android !== screen) return;
        this.message = reason;
        void this.toggle('screen');
      });
    this.android = screen;
    try { screen.start(grant, this.members.map(peer => peer.id)); } catch (error) {
      this.android = undefined;
      await this.session.publish(this.id, 'screen', false);
      throw error;
    }
  }

  private micEnabled() {
    return this.local.microphone?.getAudioTracks()[0]?.enabled === true;
  }

  // Silencing the sender must not tear down the receiver or change the audio route.
  private async syncMicrophone() {
    // Only serialize the network writes. A slow previous request must never block a local mute.
    if (this.micPublishing || this.abort.signal.aborted) return;
    this.micPublishing = true;
    try {
      do {
        const enabled = this.micEnabled();
        await this.session.publish(this.id, 'microphone', enabled);
        this.micSyncPending = enabled !== this.micEnabled();
      } while (this.micSyncPending && !this.abort.signal.aborted);
    } catch (error) {
      if (error instanceof TeamApiError && [401, 403, 404].includes(error.status)) this.fail(error);
      else this.micSyncPending = true;
    } finally {
      this.micPublishing = false;
      this.show();
    }
  }

  async toggle(source: Source) {
    if (!this.joined || this.busy.has(source) || this.abort.signal.aborted) return;
    if (source === 'microphone' && this.local.microphone) {
      const track = this.local.microphone.getAudioTracks()[0];
      track.enabled = !track.enabled;
      this.message = '';
      this.show();
      void this.syncMicrophone();
      return;
    }
    this.busy.add(source);
    if (!(source === 'screen' && this.android)) this.message = '';
    this.show();
    let acquired: MediaStream | undefined;
    try {
      if (source === 'screen' && this.android) {
        this.android.close();
        this.android = undefined;
        this.chooseApp = undefined;
        await this.unpublish(source);
      } else if (source === 'screen' && hasAndroidScreen()) {
        await this.startAndroidScreen();
      } else if (this.local[source]) {
        await this.unpublish(source);
      } else {
        acquired = await capture(source);
        if (this.abort.signal.aborted) return;
        this.pending.add(acquired);
        const track = acquired.getTracks()[0];
        if (source !== 'microphone') await this.session.publish(this.id, source, true);
        if (this.abort.signal.aborted) return;
        this.local[source] = acquired;
        this.pending.delete(acquired);
        track.onended = () => { void this.deviceEnded(source, track); };
        await this.replace(source, track);
        if (source === 'microphone') void this.syncMicrophone();
        if (track.readyState === 'ended') await this.deviceEnded(source, track);
      }
    } catch (error) {
      if (error instanceof TeamApiError && error.status !== 409) this.fail(error);
      else if (this.local[source] || (acquired && !(error instanceof TeamApiError))) this.fail(error);
      else this.message = captureError(source, error);
    } finally {
      if (acquired && acquired !== this.local[source]) { this.pending.delete(acquired); stop(acquired); }
      this.busy.delete(source);
      this.show();
    }
  }

  private async deviceEnded(source: Source, track: MediaStreamTrack) {
    if (this.local[source]?.getTracks()[0] !== track) return;
    this.busy.add(source);
    this.message = source === 'screen' ? '화면 공유가 종료됐어요.' : labels[source] + ' 송출이 중단됐어요. 장치를 확인하고 다시 켜 주세요.';
    try { await this.unpublish(source); }
    catch (error) { this.fail(error); }
    finally { this.busy.delete(source); this.show(); }
  }

  private async unpublish(source: Source) {
    const stream = this.local[source];
    delete this.local[source];
    if (stream) for (const track of stream.getTracks()) { track.onended = null; track.stop(); }
    this.show();
    if (source === 'microphone') { void this.syncMicrophone(); return; }
    try { await Promise.all([this.replace(source, null), this.session.publish(this.id, source, false)]); }
    catch (error) { this.fail(error); }
  }

  private disconnected = () => this.close(interrupted);
  private fail(error: unknown) {
    if (error instanceof TeamApiError && error.status === 429) {
      const wait = error.retrySeconds ? `${error.retrySeconds}초` : '잠시';
      this.close(`통화 요청이 많아요. ${wait} 후 다시 입장해 주세요.`);
      return;
    }
    const accessChanged = error instanceof TeamApiError && [401, 403, 404].includes(error.status);
    this.close(accessChanged ? '통화가 종료됐거나 접근 권한이 바뀌었어요. 로그인과 참여 권한을 확인해 주세요.' : interrupted, accessChanged);
  }

  close(message = '', accessChanged = false) {
    if (this.abort.signal.aborted) return;
    if (message === interrupted && this.local.screen && this.android) {
      message += ' 앱 공유도 종료됐어요. 다시 입장하면 공유할 앱을 다시 선택해 주세요.';
    }
    this.android?.close();
    this.android = undefined;
    this.abort.abort();
    window.clearTimeout(this.timer);
    window.removeEventListener('offline', this.disconnected);
    window.removeEventListener('pagehide', this.disconnected);
    document.removeEventListener('freeze', this.disconnected);
    for (const id of this.links.keys()) this.drop(id);
    for (const source of sources) { stop(this.local[source]); delete this.local[source]; }
    this.pending.forEach(stop);
    this.pending.clear();
    this.session.leave(this.id);
    this.ended(message, accessChanged);
  }
}
