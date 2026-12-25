import type { MeetingStatus } from '../meeting/meetingApi';
import { readTeamJson, write } from '../../shared/api/http';
import { teamApiPath } from '../team/teamApi';

type TaskSource = { teamId: string; meetingId: string; preparationId: string; meetingStatus: MeetingStatus };
export type PersonalTask = {
  id: string; title: string; plannedDate: string | null; capturedDate: string | null; dueAt: string | null; completedAt: string | null;
  memo: string | null; version: number; source: TaskSource | null;
};
export type PersonalEvent = {
  id: string; title: string; startsAt: string; endsAt: string | null; memo: string | null; version: number;
};
export type Today = {
  date: string; timeZone: 'Asia/Seoul';
  meetings: { id: string; teamId: string; title: string; startsAt: string }[];
  tasks: PersonalTask[];
  events: PersonalEvent[];
  unplannedTasks: PersonalTask[];
  unplannedNextCursor?: string | null;
  progress: { total: number; done: number };
};
export type PlannerKind = 'task' | 'event';
export type PlannerItem = PersonalTask | PersonalEvent;
export type PlanFields = { title: string; memo: string | null } & (
  { plannedDate: string | null; dueAt: string | null } | { startsAt: string; endsAt: string | null });
export type TaskChanges = { isCompleted: boolean } | { memo: string | null };
const taskPath = (id: string) => '/api/today/tasks/' + encodeURIComponent(id);

export const getToday = (signal: AbortSignal) => readTeamJson<Today>('/api/today?pagedUnplanned=true', signal);
export const getPlannerDay = (date: string, signal: AbortSignal) => readTeamJson<Today>('/api/planner/days/' + date + '?pagedUnplanned=true', signal);
export const getUnplannedPage = (cursor: string | null, signal: AbortSignal, accountId: string) =>
  readTeamJson<{ items: PersonalTask[]; nextCursor: string | null }>(
    '/api/today/unplanned' + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), signal, accountId);
export const getPersonalTask = (taskId: string, signal: AbortSignal) =>
  readTeamJson<PersonalTask>(taskPath(taskId), signal);

const plannerPath = (kind: PlannerKind, id?: string) => '/api/planner/' + kind + 's' + (id ? '/' + encodeURIComponent(id) : '');

export function getPlannerItem(kind: PlannerKind, id: string, signal: AbortSignal) {
  return readTeamJson<PlannerItem>(plannerPath(kind, id), signal);
}

export async function savePlannerItem(kind: PlannerKind, accountId: string, fields: PlanFields,
    baseline: PlannerItem | null, key: string, signal: AbortSignal) {
  const body = baseline ? { ...fields, expectedVersion: baseline.version,
    ...('completedAt' in baseline ? { isCompleted: !!baseline.completedAt } : {}) } : fields;
  const response = await write(plannerPath(kind, baseline?.id), accountId, signal, {
    method: baseline ? 'PUT' : 'POST', headers: baseline ? undefined : { 'Idempotency-Key': key },
    body: JSON.stringify(body),
  });
  return { item: await response.json() as PlannerItem, created: !baseline && response.status === 201 };
}

export async function deletePlannerItem(kind: PlannerKind, accountId: string, item: PlannerItem, signal: AbortSignal) {
  await write(plannerPath(kind, item.id) + '?expectedVersion=' + item.version, accountId, signal, { method: 'DELETE' });
}

export async function updatePersonalTask(taskId: string, accountId: string,
    patch: TaskChanges & { expectedVersion: number }, signal: AbortSignal): Promise<PersonalTask> {
  return (await write(taskPath(taskId), accountId, signal, { method: 'PATCH', body: JSON.stringify(patch) })).json();
}

export async function capturePreparation(teamId: string, meetingId: string, preparationId: string,
    accountId: string, signal: AbortSignal): Promise<PersonalTask> {
  const path = teamApiPath(teamId) + '/meetings/' + encodeURIComponent(meetingId)
    + '/preparations/' + encodeURIComponent(preparationId) + '/capture';
  return (await write(path, accountId, signal, { method: 'POST' })).json();
}
