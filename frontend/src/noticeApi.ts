import { readTeamJson, write } from './shared/api/http';
import { teamApiPath } from './features/team/teamApi';

export type NoticeCompose = {
  title: string; body: string; audience: 'SELECTED' | 'TEAM'; membershipIds: string[];
  deliverAt: string | null; sourceMessageId: string | null;
};

export type NoticeDispatch = {
  id: string; kind: 'DIRECT' | 'TEAM' | 'ABSENT_MINUTES' | 'SCHEDULE_UPDATE' | 'PREPARATION'; title: string; deliverAt: string;
  status: 'PENDING' | 'PUBLISHED' | 'CANCELED'; recipientCount: number;
  meetingId: string | null; sourceMessageId: string | null; publicationId: string | null;
};

export type InboxNotice = {
  id: string; dispatchId: string; teamId: string; meetingId: string | null; publicationId: string | null;
  title: string; body: string; createdAt: string; readAt: string | null;
};

type Page<T> = { items: T[]; nextCursor: string | null };

function query(cursor: string | null) {
  return cursor ? '?cursor=' + encodeURIComponent(cursor) : '';
}

export const listNotices = (teamId: string, cursor: string | null, signal: AbortSignal) =>
  readTeamJson<Page<NoticeDispatch>>(teamApiPath(teamId) + '/notices' + query(cursor), signal);

export const getInbox = (cursor: string | null, signal: AbortSignal) =>
  readTeamJson<Page<InboxNotice> & { unreadCount: number }>('/api/notices' + query(cursor), signal);

export async function markNoticeRead(id: string, accountId: string, signal: AbortSignal): Promise<InboxNotice> {
  return (await write('/api/notices/' + encodeURIComponent(id) + '/read', accountId, signal, { method: 'PUT' })).json();
}

export async function composeNotice(teamId: string, meetingId: string | undefined, accountId: string,
    body: NoticeCompose, key: string, signal: AbortSignal): Promise<NoticeDispatch> {
  const scope = meetingId ? '/meetings/' + encodeURIComponent(meetingId) : '';
  return (await write(teamApiPath(teamId) + scope + '/notices', accountId, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify(body),
  })).json();
}

export async function cancelNotice(teamId: string, noticeId: string, accountId: string, signal: AbortSignal) {
  await write(teamApiPath(teamId) + '/notices/' + encodeURIComponent(noticeId), accountId, signal, { method: 'DELETE' });
}

export async function notifyAbsent(teamId: string, meetingId: string, publicationId: string, accountId: string,
    key: string, signal: AbortSignal): Promise<NoticeDispatch> {
  const path = teamApiPath(teamId) + '/meetings/' + encodeURIComponent(meetingId)
    + '/minutes/' + encodeURIComponent(publicationId) + '/absent-notice';
  return (await write(path, accountId, signal, { method: 'POST', headers: { 'Idempotency-Key': key } })).json();
}
