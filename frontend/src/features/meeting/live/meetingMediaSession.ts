import { readAccount, readCsrfToken, sessionRequest } from '../../../shared/api/session';
import { TeamApiError } from '../../../shared/api/http';
import { teamApiPath } from '../../team/teamApi';

export type Source = 'microphone' | 'camera' | 'screen';
export type Participant = { id: string; membershipId: string } & Record<Source, boolean>;
export type Description = { sequence: number; sender: string; type: 'offer' | 'answer'; sdp: string };
export type RoomState = { selfId: string; peers: Participant[]; signals: Description[]; ice: RTCConfiguration };

export class MeetingMediaSession {
  private readonly path: string;
  private readonly joinKey = crypto.randomUUID();
  private token: string | null = null;

  constructor(team: string, meeting: string, private actor: string, private signal: AbortSignal) {
    this.path = teamApiPath(team) + '/meetings/' + encodeURIComponent(meeting) + '/media-session';
  }

  async join(): Promise<RoomState> {
    const [token, account] = await Promise.all([readCsrfToken(this.signal), readAccount(this.signal)]);
    if (!token || account?.id !== this.actor) throw new TeamApiError(401, 'AUTH_REQUIRED');
    this.token = token;
    return (await this.request('', 'POST')).json();
  }

  async sync(id: string, after: number): Promise<RoomState> {
    return (await this.request('/' + id + '/sync?after=' + after, 'POST')).json();
  }

  sendDescription(id: string, peer: string, description: RTCSessionDescriptionInit) {
    return this.request('/' + id + '/signals/' + peer, 'PUT', description);
  }

  async startNativeScreen(id: string): Promise<string> {
    const response = await this.request('/' + id + '/native-screen', 'POST');
    return (await response.json()).grant;
  }

  publish(id: string, source: Source, enabled: boolean) {
    return this.request('/' + id + '/sources/' + source.toUpperCase(), 'PUT', { enabled });
  }

  leave(id: string) {
    if (this.token && id) void fetch(this.path + '/' + id, { method: 'DELETE', credentials: 'same-origin',
      keepalive: true, headers: { 'X-CSRF-TOKEN': this.token } }).catch(() => {});
  }

  private async request(path: string, method: string, body?: object) {
    const headers = new Headers({ 'X-CSRF-TOKEN': this.token! });
    if (!path) headers.set('Idempotency-Key', this.joinKey);
    if (body) headers.set('Content-Type', 'application/json');
    const response = await sessionRequest(this.path + path, AbortSignal.any([this.signal, AbortSignal.timeout(8000)]), {
      method, headers,
      body: body && JSON.stringify(body),
    });
    if (!response.ok) throw new TeamApiError(response.status, (await response.json().catch(() => null))?.code ?? '');
    return response;
  }
}
