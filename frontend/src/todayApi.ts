import type { MeetingStatus } from './meetingApi';
import { readTeamJson, teamApiPath, write } from './teamApi';

type TaskSource = { teamId: string; meetingId: string; preparationId: string; meetingStatus: MeetingStatus };
export type PersonalTask = {
  id: string; title: string; plannedDate: string; dueAt: string | null; completedAt: string | null;
  memo: string | null; version: number; source: TaskSource | null;
};
export type Today = {
  date: string; timeZone: 'Asia/Seoul';
  meetings: { id: string; teamId: string; title: string; startsAt: string }[];
  tasks: PersonalTask[];
};
export type TaskChanges = { isCompleted: boolean } | { memo: string | null };
const taskPath = (id: string) => '/api/today/tasks/' + encodeURIComponent(id);

export const getToday = (signal: AbortSignal) => readTeamJson<Today>('/api/today', signal);
export const getPersonalTask = (taskId: string, signal: AbortSignal) =>
  readTeamJson<PersonalTask>(taskPath(taskId), signal);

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
