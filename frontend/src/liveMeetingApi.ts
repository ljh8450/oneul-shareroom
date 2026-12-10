import type { CatalogPage } from './features/meeting/catalogApi';
import type { DraftBlock } from './features/meeting/meetingDraftApi';
import { readTeamJson, write } from './shared/api/http';
import { teamApiPath } from './features/team/teamApi';

export type StageMode = 'SLIDES' | 'DISCUSSION';
export type Stage = {
  status: 'NOT_STARTED' | 'LIVE' | 'ENDED'; mode: StageMode; materialId: string | null; materialVersion: number | null;
  slideIndex: number | null; title: string | null; slideCount: number; slide: DraftBlock | null;
  updatedAt: string | null; version: number;
};
export type Deck = { id: string; version: number; title: string; slideCount: number };
export type LiveStageCard = { teamId: string; meetingId: string; title: string; stage: Stage };
export type Anchor = {
  kind: 'MEETING' | 'SLIDE' | 'DOCUMENT' | 'CAPTURE'; referenceId: string | null; versionId: string | null;
  sourceVersion: number | null; pageOrSlide: number | null; paragraph: string | null; x: number | null; y: number | null;
};
export type FeedbackKind = 'QUESTION' | 'FEEDBACK';
export type Feedback = {
  id: string; sequence: number; kind: FeedbackKind; body: string; anchor: Anchor; status: 'OPEN' | 'RESOLVED';
  authorMembershipId: string; version: number; createdAt: string;
};
export type Chat = { id: string; sequence: number; authorMembershipId: string; body: string; createdAt: string };
export type TransferTarget = 'NEXT_AGENDA' | 'NEXT_PREPARATION' | 'MY_TASK';
export type TransferItem = {
  feedbackId: string; sourceVersion: number; sourceBody: string; target: TransferTarget;
  targetMeetingId: string | null; destinationId: string; createdAt: string;
};
export type AgendaItem = { id: string; body: string; sourceMeetingId: string; createdAt: string };

const room = (teamId: string, meetingId: string) => teamApiPath(teamId) + '/meetings/' + encodeURIComponent(meetingId);
const resource = (teamId: string, meetingId: string, path: string) => room(teamId, meetingId) + path;
const stagePath = (teamId: string, meetingId: string) => resource(teamId, meetingId, '/stage');
export const eventPath = (teamId: string, meetingId: string) => resource(teamId, meetingId, '/events');
export const historyCursor = (item: { sequence: number }) => String(item.sequence);

function page<T>(path: string, cursor: string | null, signal: AbortSignal) {
  return readTeamJson<CatalogPage<T>>(path + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), signal);
}

async function send<T>(path: string, actor: string, signal: AbortSignal, method: 'POST' | 'PUT' | 'PATCH', body: unknown, key?: string) {
  const response = await write(path, actor, signal, {
    method, body: JSON.stringify(body), headers: key ? { 'Idempotency-Key': key } : undefined,
  });
  return response.json() as Promise<T>;
}

export const getTodayStages = (signal: AbortSignal) => readTeamJson<{ items: LiveStageCard[] }>('/api/today/live-stages', signal);
export const getStage = (teamId: string, meetingId: string, signal: AbortSignal) => readTeamJson<Stage>(stagePath(teamId, meetingId), signal);
export const getDecks = (teamId: string, meetingId: string, cursor: string | null, signal: AbortSignal) =>
  page<Deck>(stagePath(teamId, meetingId) + '/decks', cursor, signal);
type StageWrite = Pick<Stage, 'status' | 'mode' | 'materialId' | 'materialVersion' | 'slideIndex'> & { expectedVersion: number };
export const setStage = (teamId: string, meetingId: string, actor: string, body: StageWrite, signal: AbortSignal) =>
  send<Stage>(stagePath(teamId, meetingId), actor, signal, 'PUT', body);
export const getFeedback = (teamId: string, meetingId: string, cursor: string | null, signal: AbortSignal) =>
  page<Feedback>(resource(teamId, meetingId, '/feedback'), cursor, signal);
export const postFeedback = (teamId: string, meetingId: string, actor: string, body: Pick<Feedback, 'kind' | 'body' | 'anchor'>,
    key: string, signal: AbortSignal) => send<Feedback>(resource(teamId, meetingId, '/feedback'), actor, signal, 'POST', body, key);
export const setFeedbackStatus = (teamId: string, meetingId: string, id: string, actor: string,
    body: { status: Feedback['status']; expectedVersion: number }, signal: AbortSignal) =>
  send<Feedback>(resource(teamId, meetingId, '/feedback/' + encodeURIComponent(id)), actor, signal, 'PATCH', body);
export const getChat = (teamId: string, meetingId: string, cursor: string | null, signal: AbortSignal) =>
  page<Chat>(resource(teamId, meetingId, '/chat'), cursor, signal);
export const postChat = (teamId: string, meetingId: string, actor: string, body: string, key: string, signal: AbortSignal) =>
  send<Chat>(resource(teamId, meetingId, '/chat'), actor, signal, 'POST', { body }, key);
export const getChatSource = (teamId: string, meetingId: string, signal: AbortSignal) =>
  readTeamJson<{ message: Chat | null }>(resource(teamId, meetingId, '/chat/notice-source'), signal);
export const setChatSource = (teamId: string, meetingId: string, actor: string, messageId: string, signal: AbortSignal) =>
  send<{ message: Chat }>(resource(teamId, meetingId, '/chat/notice-source'), actor, signal, 'PUT', { messageId });
export const getTransfers = (teamId: string, meetingId: string, signal: AbortSignal) =>
  readTeamJson<{ items: TransferItem[]; nextMeetingId: string | null }>(resource(teamId, meetingId, '/feedback-transfers'), signal);
export const moveFeedback = (teamId: string, meetingId: string, actor: string, feedbackIds: string[], target: TransferTarget,
    targetMeetingId: string | null, key: string, signal: AbortSignal) =>
  send<{ feedbackIds: string[]; createdIds: string[] }>(resource(teamId, meetingId, '/feedback-transfers'), actor, signal,
    'POST', { feedbackIds, target, targetMeetingId }, key);
export const getAgenda = (teamId: string, meetingId: string, signal: AbortSignal) =>
  readTeamJson<{ items: AgendaItem[] }>(resource(teamId, meetingId, '/followup-agenda'), signal);
