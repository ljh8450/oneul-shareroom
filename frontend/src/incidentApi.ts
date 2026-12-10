import { readTeamJson, write } from './shared/api/http';

export const incidentKinds = { UNAVAILABLE: '서비스 접근 불가', REQUEST_FAILURE: '요청 오류',
  DELIVERY_DELAY: '발송 지연·실패', WORKFLOW_FAILURE: '처리 실패' };
export const incidentComponents = { WEB: '웹', ACCOUNT: '계정', MEETING: '회차', PUSH: '푸시' };
export const incidentImpacts = { SINGLE_CASE: '개별 사례', PARTIAL: '일부 영향', SERVICE_WIDE: '서비스 전반' };
export const incidentStates = { READY: '등록 대기', CREATING: '등록 중', CHECK: '등록 결과 대조 대기',
  CHECKING: '등록 결과 대조 중', LINKED: '이슈 연결됨', BLOCKED: '등록 실패', MANUAL: '수동 확인 필요' };

export type IncidentClass = { kind: keyof typeof incidentKinds; component: keyof typeof incidentComponents;
  impact: keyof typeof incidentImpacts };
export type Incident = IncidentClass & { id: string; environment: string; detectedAt: string; recoveredAt: string | null;
  state: keyof typeof incidentStates; attemptCount: number; githubNumber: number | null; githubUrl: string | null;
  errorCode: string | null };
type IncidentDetail = { incident: Incident; actions: { action: string; at: string; errorCode: string | null }[] };
type TicketIncident = { incident: Incident | null };
const base = '/api/operator/incidents';
const ticketPath = (id: string) => '/api/operator/tickets/' + encodeURIComponent(id) + '/incident';
const path = (id: string) => base + '/' + encodeURIComponent(id);

export const getTicketIncident = (id: string, signal: AbortSignal) => readTeamJson<TicketIncident>(ticketPath(id), signal);
export const listIncidents = (cursor: string | null, signal: AbortSignal) =>
  readTeamJson<{ items: Incident[]; nextCursor: string | null }>(base + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), signal);
export const getIncident = (id: string, signal: AbortSignal) => readTeamJson<IncidentDetail>(path(id), signal);

export async function promoteIncident(id: string, actor: string, fields: IncidentClass, signal: AbortSignal): Promise<TicketIncident> {
  return (await write(ticketPath(id), actor, signal, { method: 'POST', body: JSON.stringify(fields) })).json();
}

export async function retryIncident(id: string, actor: string, signal: AbortSignal): Promise<Incident> {
  return (await write(path(id) + '/retry', actor, signal, { method: 'POST' })).json();
}

export async function closeIncident(id: string, actor: string, signal: AbortSignal): Promise<Incident> {
  return (await write(path(id) + '/recovered', actor, signal, { method: 'PUT' })).json();
}
