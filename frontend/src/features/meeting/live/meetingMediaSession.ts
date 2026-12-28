import { readAccount, readCsrfToken, sessionRequest, withTimeout } from '../../../shared/api/session';
import { TeamApiError } from '../../../shared/api/http';

export type Source = 'microphone' | 'camera' | 'screen';
export type Participant = { id: string; membershipId: string } & Record<Source, boolean>;
export type Description = { sequence: number; sender: string; type: 'offer' | 'answer'; sdp: string };
export type RoomState = { selfId: string; peers: Participant[]; signals: Description[]; ice: RTCConfiguration };

export class MeetingMediaSession {
  private readonly path: string;
  private readonly joinKey = crypto.randomUUID();
  private token: string | null = null;

  constructor(room: string, private actor: string, private signal: AbortSignal) {
    this.path = room + '/media-session';
  }

  async join(): Promise<RoomState> {
    const [token, account] = await withTimeout(this.signal, 10000,
      signal => Promise.all([readCsrfToken(signal), readAccount(signal)]));
    if (!token || account?.id !== this.actor) throw new TeamApiError(401, 'AUTH_REQUIRED');
    this.token = token;
    return this.roomState('');
  }

  async sync(id: string, after: number): Promise<RoomState> {
    return this.roomState('/' + id + '/sync?after=' + after);
  }

  private async roomState(path: string): Promise<RoomState> {
    // A 5s heartbeat and both sync attempts (including backoff) must fit the
    // 20s lease. A lost admission response is replayed with the same join key.
    const load = () => this.request<RoomState>(path, 'POST', undefined, path ? 6500 : 8000);
    try { return await load(); }
    catch (error) {
      if (this.signal.aborted || (error instanceof TeamApiError && error.status < 500)) throw error;
      await new Promise(resolve => window.setTimeout(resolve, 250));
      return load();
    }
  }

  sendDescription(id: string, peer: string, description: RTCSessionDescriptionInit) {
    return this.request('/' + id + '/signals/' + peer, 'PUT', description);
  }

  async startNativeScreen(id: string): Promise<string> {
    const response = await this.request<{ grant: string }>('/' + id + '/native-screen', 'POST');
    return response.grant;
  }

  publish(id: string, source: Source, enabled: boolean) {
    return this.request('/' + id + '/sources/' + source.toUpperCase(), 'PUT', { enabled });
  }

  leave(id: string) {
    if (this.token && id) void fetch(this.path + '/' + id, { method: 'DELETE', credentials: 'same-origin',
      keepalive: true, headers: { 'X-CSRF-TOKEN': this.token } }).catch(() => {});
  }

  private async request<T = void>(path: string, method: string, body?: object, timeout = 8000): Promise<T> {
    const headers = new Headers({ 'X-CSRF-TOKEN': this.token! });
    if (!path) headers.set('Idempotency-Key', this.joinKey);
    if (body) headers.set('Content-Type', 'application/json');
    return withTimeout(this.signal, timeout, async signal => {
      const response = await sessionRequest(this.path + path, signal, {
        method, headers, body: body && JSON.stringify(body),
      });
      if (!response.ok) {
        const body = await response.json().catch(() => null);
        const retry = response.headers.get('Retry-After') ?? '';
        const seconds = /^\d+$/.test(retry) ? Number(retry) : 0;
        throw new TeamApiError(response.status, body?.code ?? '', undefined,
          Number.isSafeInteger(seconds) && seconds > 0 ? seconds : undefined);
      }
      return response.status === 204 ? undefined : response.json();
    });
  }
}
