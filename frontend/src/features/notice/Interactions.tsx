import { useCallback, useState } from 'react';
import { readTeamJson, TeamApiError, write } from '../../shared/api/http';
import { useQuietPoll } from '../../shared/api/useQuietPoll';
import { withTimeout } from '../../shared/api/session';
import { usePageQuery } from '../../shared/api/useTeamRequests';
import type { CheerCode } from '../../shared/ui/CheerChoices';
import { cheersFragment, friendsPath, meetingPath, navigateTo, teamPath } from '../../teamEntry';
import { refreshInbox } from './InboxBadge';

export type Interaction = { id: string; eventId: string; scopeId: string;
  label: string; happenedAt: string; unread: boolean } & (
    {kind: 'FRIEND_REQUEST' | 'FRIEND_ACCEPTED'; teamId: null} |
    {kind: 'FRIEND'; teamId: null; cheer?: CheerCode | null; teamInvitation?: boolean} |
    {kind: 'TEAM' | 'MEETING' | 'CHEER'; teamId: string}
  );

function destination(item: Interaction) {
  switch (item.kind) {
    case 'FRIEND_REQUEST': return friendsPath + '#request-' + item.scopeId;
    case 'FRIEND_ACCEPTED':
    case 'FRIEND': return item.kind === 'FRIEND' && item.cheer ? null : friendsPath + '#chat-' + item.scopeId;
    case 'MEETING': return meetingPath(item.teamId, item.scopeId) + '#meeting-chat';
    case 'TEAM': return teamPath(item.teamId) + '#team-chat';
    case 'CHEER': {
      const hash = '#cheers-' + item.eventId;
      return teamPath(item.teamId) + (cheersFragment.test(hash) ? hash : '#cheers');
    }
  }
}

export function useInteractions(accountId: string, active: boolean, checkSession: () => void, tick: number) {
  const [poll, refresh] = useState(0);
  const read = useCallback(async (signal: AbortSignal) => {
    const data = await withTimeout(signal, 20_000, child =>
      readTeamJson<{viewer: string; items: Interaction[]}>('/api/interactions', child));
    if (data.viewer !== accountId) throw new TeamApiError(401,'AUTH_REQUIRED');
    return data.items;
  }, [accountId]);
  const query = usePageQuery(read, active, checkSession, true, tick + poll);
  useQuietPoll('interactions', active, query, refresh);
  const items = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : [];
  const error = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  return { ...query, items, error, unread: items.filter(i => i.unread).length };
}

export async function openInteraction(item: Interaction, accountId: string, signal: AbortSignal) {
  await write('/api/interactions/' + item.id + '/read/' + item.eventId, accountId, signal, { method: 'POST' });
  if (signal.aborted) return;
  const path = destination(item);
  if (path) navigateTo(path);
  else refreshInbox();
}
