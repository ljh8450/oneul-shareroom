import { useCallback } from 'react';
import { readTeamJson, TeamApiError, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { RequestError } from '../../shared/ui/RequestError';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { cheersFragment, friendsPath, meetingPath, navigateTo, teamPath } from '../../teamEntry';

const names = { FRIEND_REQUEST: '친구 요청', FRIEND_ACCEPTED: '친구 요청 수락', FRIEND: '친구 채팅',
  TEAM: '팀 채팅', MEETING: '통화 채팅', CHEER: '응원' };
type Item = { id: string; eventId: string; scopeId: string;
  label: string; happenedAt: string; unread: boolean } & (
    {kind: 'FRIEND_REQUEST' | 'FRIEND_ACCEPTED' | 'FRIEND'; teamId: null} |
    {kind: 'TEAM' | 'MEETING' | 'CHEER'; teamId: string}
  );

function destination(item: Item) {
  switch (item.kind) {
    case 'FRIEND_REQUEST': return friendsPath + '#request-' + item.scopeId;
    case 'FRIEND_ACCEPTED':
    case 'FRIEND': return friendsPath + '#chat-' + item.scopeId;
    case 'MEETING': return meetingPath(item.teamId, item.scopeId) + '#meeting-chat';
    case 'TEAM': return teamPath(item.teamId) + '#team-chat';
    case 'CHEER': {
      const hash = '#cheers-' + item.eventId;
      return teamPath(item.teamId) + (cheersFragment.test(hash) ? hash : '#cheers');
    }
  }
}

export function useInteractions(accountId: string, active: boolean, checkSession: () => void, tick: number) {
  const read = useCallback(async (signal: AbortSignal) => {
    const data = await readTeamJson<{viewer: string; items: Item[]}>('/api/interactions', signal);
    if (data.viewer !== accountId) throw new TeamApiError(401,'AUTH_REQUIRED');
    return data.items;
  }, [accountId]);
  const query = useTeamQuery(read, active, checkSession, true, tick);
  const items = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : [];
  const error = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  return { ...query, items, error, unread: items.filter(i => i.unread).length };
}

export function Interactions({ accountId, checkSession, query, filter }: {
  accountId: string; checkSession: () => void; query: ReturnType<typeof useInteractions>; filter: string;
}) {
  const action = useTeamAction(checkSession);
  const { error } = query;
  const items = query.items.filter(i => filter === '전체' || filter === (i.unread ? '안 읽음' : '읽음'));
  return <section aria-label="친구·응원·채팅">
    <h2>친구·응원·채팅</h2>
    {!error && action.error instanceof TeamApiError && action.error.status === 404
      ? <p role="status">알림이 바뀌었거나 만료됐어요. 최신 목록을 확인해 주세요.</p>
      : <RequestError error={error ?? action.error} />}
    {error != null && <button className="team-secondary" onClick={query.reload}>다시 확인</button>}
    {items.length > 0 ? <ul className="meeting-preparations catalog-items">
      {items.map(item => <li key={item.id} className={'notice-row' + (item.unread ? ' notice-unread' : '')}>
        <strong id={'activity-' + item.id}>{item.label} · {names[item.kind]} {item.unread && ' · 새 알림'}</strong>
        <p className="team-meta"><SeoulDate value={item.happenedAt} /></p>
        <button type="button" className="team-text-button" disabled={action.busy || query.checking}
          aria-describedby={'activity-' + item.id}
          onClick={() => void action.run(async signal => {
            try {
              await write('/api/interactions/' + item.id + '/read/' + item.eventId,accountId,signal,{method:'POST'});
              if (!signal.aborted) navigateTo(destination(item));
            } catch (e) { if (!signal.aborted) query.reload(); throw e; }
          })}>{item.kind === 'FRIEND_REQUEST' ? '친구 요청 확인' :
            item.kind === 'FRIEND_ACCEPTED' ? '친구와 대화하기' : names[item.kind] + ' 열기'}</button>
      </li>)}
    </ul> : !error && !query.loading && <p className="team-meta">
      {filter === '전체' ? '최근 30일 동안 친구·응원·채팅 알림이 없어요.' : '해당하는 알림이 없어요.'}</p>}
  </section>;
}
