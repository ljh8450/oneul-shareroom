import { readTeamJson, write } from '../../shared/api/http';

export const kinds = {PERSONAL_PLAN:'메모에서 개인 계획',PERSONAL_AUDIO:'음성 메모',INK_OR_SKETCH:'필기·스케치',TEAM_AGENDA:'안건 초안',
  TEAM_MINUTES:'회의록 초안',TEAM_SLIDES:'발표 초안',SEMANTIC_FEEDBACK:'유사 피드백 묶기',MEETING_TRANSCRIPT:'회의 녹음·전사'} as const;
export type Kind = keyof typeof kinds;
export type Source = {id:string;title:string};
export type Target = Source & {resource:'TASK'|'EVENT'|'ROUTINE'|'REFLECTION'};
export type Value = {title:string;[key:string]:string|boolean|null};
type Proposal={id:string;evidence?:string;action:string;resource:string;expectedVersion:number|null;before:Value|null;after:Value;needsConfirmation:string[]};
type App={id:string;undoneAt:string|null;appliedChangeIds:string[]};
export type Entry = {id:string;kind:Kind;status:string;createdAt?:string};
export type Job = Entry & {input: {sources?:{id:string;name?:string;title?:string;body?:string;url?:string}[];text?:string;audio?:string;photo?:string;image?:string;ink?:string;deleted?:boolean;
  feedbackIds?:string[];assetIds?:string[];sourceMaterialIds?:string[];area?:{x:number;y:number;width:number;height:number}} | null;
  result:{proposals:Proposal[];fieldSuggestion?:string;transcriptText?:string;clusters:{label:string;feedbackIds:string[]}[]}|null;errorCode?:string;applications:App[]};
export type Consent = {ready:boolean;allowed:boolean;epoch:string;policyVersion:string};

export const jobsPath = '/api/ai/jobs';

export function recordingConsentPath(teamId?: string, meetingId?: string) {
  return '/api/teams/' + teamId + '/meetings/' + meetingId + '/recording-consent/me';
}

export function getPlannerTargets(date: string, signal: AbortSignal) {
  return readTeamJson<Target[]>('/api/ai/planner-targets?date=' + date, signal);
}

export function getJobs(teamId: string | undefined, meetingId: string | undefined, signal: AbortSignal) {
  const scope = teamId ? '?' + new URLSearchParams({teamId, meetingId: meetingId!}) : '';
  return readTeamJson<Entry[]>(jobsPath + scope, signal);
}

export function getJob(id: string, signal: AbortSignal) {
  return readTeamJson<Job>(jobsPath + '/' + id, signal);
}

export function getJobStatus(id: string, signal: AbortSignal) {
  return readTeamJson<{status:string; inputDeleted:boolean}>(jobsPath + '/' + id + '/status', signal);
}

export { exceedsAiLimit, pollVisible } from './aiReview';

export function getCurrentTarget(id: string, signal: AbortSignal) {
  return readTeamJson<Record<string, unknown>>(jobsPath + '/' + id + '/current', signal);
}

export function getConsent(path: string, signal: AbortSignal, expectedAccount?: string) {
  return readTeamJson<Consent>(path, signal, expectedAccount);
}

export function createAiWriter(accountId: string) {
  const keys = new Map<string, string>();
  async function send<T>(url: string, method: string, signal: AbortSignal, body?: unknown): Promise<T> {
    const payload = body === undefined ? undefined : JSON.stringify(body);
    // Retrying an ambiguous write needs the same key, never a cached copy of the audio.
    const digest = payload === undefined ? '' : Array.from(new Uint8Array(
      await crypto.subtle.digest('SHA-256',new TextEncoder().encode(payload))
    )).join('.');
    const fingerprint = url + '|' + method + '|' + digest;
    const key = keys.get(fingerprint) ?? crypto.randomUUID();
    keys.set(fingerprint, key);
    const response = await write(url, accountId, signal, {
      method, body: payload, headers: { 'Idempotency-Key': key },
    });
    const data = response.status === 204 ? null : await response.json();
    keys.delete(fingerprint);
    return data as T;
  }
  return Object.assign(send, {clear: () => keys.clear()});
}

type UsageReport = { asOf: string; fromUtc: string; untilUtc: string; breakdown: {
  feature: keyof typeof kinds; operation: 'GENERATION' | 'TRANSCRIPTION'; model: string;
  attempts: number; successes: number; failures: number; missingUsage: number;
  inputTokens: number | null; outputTokens: number | null; audioSeconds: number | null;
}[]; day: string; currentDailyLimit: number; total: number; features: {
  feature: keyof typeof kinds; operation: 'GENERATION' | 'TRANSCRIPTION'; calls: number;
}[] };

export function getUsage(date: string, signal: AbortSignal) {
  return readTeamJson<UsageReport>('/api/operator/ai-usage' + (date ? '?date=' + encodeURIComponent(date) : ''), signal);
}
