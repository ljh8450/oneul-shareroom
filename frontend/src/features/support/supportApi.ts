import { readTeamJson, write } from '../../shared/api/http';
import { teamApiPath } from '../team/teamApi';

export const ticketCategories = { PUSH_MISSING: '알림 미수신', SCHEDULE: '일정', ACCESS: '팀 접근', OTHER: '기타' };
export const ticketStates = { OPEN: '접수', IN_PROGRESS: '답변 중', CLOSED: '완료' };
export const runStates = { QUEUED: '대기', RUNNING: '실행 중', REVIEW_OPERATOR: '운영 확인', WAITING_LEADER: '팀장 확인',
  DONE: '완료', FAILED: '실패', CANCELED: '취소' };
export const reviewReasons = { ATTENDANCE_UNCONFIRMED: '참석 확정', SHARE_CONFIRMATION: '회의록 게시' };

export type TicketWrite = { teamId: string | null; meetingId: string | null; category: keyof typeof ticketCategories; title: string; body: string };
export type Ticket = TicketWrite & { id: string; status: keyof typeof ticketStates; createdAt: string;
  replies: { body: string; repliedAt: string }[] };
export type Delivery = { id: string; attempts: number; state: string; dueAt: string; acceptedAt: string | null;
  lastErrorCode: string | null; subscriptionState: string; deviceDisplayState: string; retryable: boolean };
export type Timeline = { ticketId: string; deliveries: Delivery[];
  items: { type: string; at: string; reasonCode: string | null; startsAt: string | null;
    scheduleRevision: number | null; actorName: string | null }[] };
export type Run = { id: string; teamId: string; meetingId: string | null; kind: string; status: keyof typeof runStates;
  attempts: number; reasonCode: string | null; updatedAt: string; delivery: Delivery };
export type RunDetail = { run: Run; events: { at: string; event: string; attempt: number | null; actorName: string | null }[] };
export type ReviewReason = keyof typeof reviewReasons;
export type Review = { id: string; runId: string; teamId: string; meetingId: string; reason: ReviewReason;
  status: 'OPEN' | 'RESOLVED'; message: string; createdAt: string; resolvedAt: string | null };

type Page<T> = { items: T[]; nextCursor: string | null };
const mine = '/api/support/tickets';
const opsTickets = '/api/operator/tickets';
const opsRuns = '/api/operator/runs';
const item = (base: string, id: string) => base + '/' + encodeURIComponent(id);
const teamReviews = (team: string) => teamApiPath(team) + '/review-requests';

function page<T>(path: string, cursor: string | null, signal: AbortSignal, status = '', category = '', scope = '') {
  const query = new URLSearchParams();
  if (cursor) query.set('cursor', cursor);
  if (status) query.set('status', status);
  if (category) query.set('category', category);
  if (scope) query.set('scope', scope);
  return readTeamJson<Page<T>>(path + (query.size ? '?' + query : ''), signal);
}

async function post<T>(path: string, account: string, key: string, signal: AbortSignal, value?: unknown): Promise<T> {
  return (await write(path, account, signal, { method: 'POST', headers: { 'Idempotency-Key': key },
    body: value === undefined ? undefined : JSON.stringify(value) })).json();
}

export const listMyTickets = (cursor: string | null, signal: AbortSignal) => page<Ticket>(mine, cursor, signal);
export const createTicket = (account: string, body: TicketWrite, key: string, signal: AbortSignal) =>
  post<Ticket>(mine, account, key, signal, body);
export const listOperatorTickets = (status: string, cursor: string | null, signal: AbortSignal, category = '', scope = '') =>
  page<Ticket>(opsTickets, cursor, signal, status, category, scope);
export const getOperatorTicket = (id: string, signal: AbortSignal) => readTeamJson<Ticket>(item(opsTickets, id), signal);
export const getTimeline = (id: string, signal: AbortSignal) => readTeamJson<Timeline>(item(opsTickets, id) + '/timeline', signal);
export const replyTicket = (id: string, account: string, body: string, close: boolean, key: string, signal: AbortSignal) =>
  post<Ticket>(item(opsTickets, id) + '/replies', account, key, signal, { body, close });
export const retryDelivery = (ticket: string, delivery: string, account: string, key: string, signal: AbortSignal) =>
  post<Delivery>(item(item(opsTickets, ticket) + '/deliveries', delivery) + '/retry', account, key, signal);
export const listRuns = (status: string, cursor: string | null, signal: AbortSignal) => page<Run>(opsRuns, cursor, signal, status);
export const getRun = (id: string, signal: AbortSignal) => readTeamJson<RunDetail>(item(opsRuns, id), signal);
export const retryRun = (id: string, account: string, key: string, signal: AbortSignal) =>
  post<Run>(item(opsRuns, id) + '/retry', account, key, signal);
export const requestReview = (id: string, account: string, reason: ReviewReason, message: string, key: string, signal: AbortSignal) =>
  post<Review>(item(opsRuns, id) + '/review-requests', account, key, signal, { reason, message });
export const listReviews = (team: string, cursor: string | null, signal: AbortSignal) => page<Review>(teamReviews(team), cursor, signal);
export async function resolveReview(team: string, id: string, account: string, signal: AbortSignal): Promise<Review> {
  return (await write(item(teamReviews(team), id) + '/resolved', account, signal, { method: 'PUT' })).json();
}
