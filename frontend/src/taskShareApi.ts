import { readTeamJson, write } from './shared/api/http';
import { teamApiPath } from './features/team/teamApi';

export type SharedTask = { id: string; sharedByMembershipId: string; title: string; dueAt: string | null; sharedAt: string };
export type SharePreview = { sourceTaskId: string; shareDueAt: boolean; expectedTitle: string; expectedDueAt: string | null };

const path = (teamId: string, meetingId: string) => teamApiPath(teamId) + '/meetings/' + encodeURIComponent(meetingId) + '/shared-tasks';

export const getShares = (teamId: string, meetingId: string, signal: AbortSignal) =>
  readTeamJson<{ items: SharedTask[] }>(path(teamId, meetingId), signal);

export async function shareTask(teamId: string, meetingId: string, actor: string, preview: SharePreview, key: string, signal: AbortSignal) {
  return (await write(path(teamId, meetingId), actor, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify(preview),
  })).json() as Promise<SharedTask>;
}

export async function revokeTaskShare(teamId: string, meetingId: string, id: string, actor: string, signal: AbortSignal) {
  await write(path(teamId, meetingId) + '/' + encodeURIComponent(id), actor, signal, { method: 'DELETE' });
}
