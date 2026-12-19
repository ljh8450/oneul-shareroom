import { useCallback, useEffect, useState } from 'react';
import { readTeamJson, TeamApiError, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { RequestError } from '../../shared/ui/RequestError';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { meetingPath, navigateTo, teamPath } from '../../teamEntry';

const names = { FRIEND: '친구 채팅', TEAM: '팀 채팅', MEETING: '통화 채팅', CHEER: '응원' };
type Item = { id: string; eventId: string; kind: keyof typeof names; scopeId: string; teamId: string;
  label: string; happenedAt: string; unread: boolean };

function destination(item: Item) {
  switch (item.kind) {
    case 'FRIEND': return '/friends#chat-' + item.scopeId;
    case 'MEETING': return meetingPath(item.teamId, item.scopeId) + '#meeting-chat';
    case 'TEAM': return teamPath(item.teamId) + '#team-chat';
    case 'CHEER': return teamPath(item.teamId) + '#cheers';
  }
}

export function Interactions({ accountId, active, checkSession }: {
  accountId: string; active: boolean; checkSession: () => void;
}) {
  const [tick, refresh] = useState(0);
  const read = useCallback(async (signal: AbortSignal) => {
    const data = await readTeamJson<{viewer: string; items: Item[]}>('/api/interactions', signal);
    if (data.viewer !== accountId) throw new TeamApiError(401,'AUTH_REQUIRED');
    return data.items;
  }, [accountId]);
  const query = useTeamQuery(read, active, checkSession, true, tick);
  const action = useTeamAction(checkSession);
  useEffect(() => {
    if (!active) return;
    const timer = window.setInterval(() => { if (!document.hidden) refresh(t => t + 1); }, 20000);
    return () => window.clearInterval(timer);
  }, [active]);
  const items = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : [];
  const error = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  return <section aria-label="응원과 채팅">
    <h2>응원과 채팅 · 읽지 않음 {items.filter(i => i.unread).length}건</h2>
    <RequestError error={error ?? action.error} />
    {error != null && <button className="team-secondary" onClick={query.reload}>다시 확인</button>}
    {items.length > 0 ? <ul className="meeting-preparations catalog-items">
      {items.map(item => <li key={item.id} className={'notice-row' + (item.unread ? ' notice-unread' : '')}>
        <strong>{item.label} · {names[item.kind]} {item.unread && ' · 새 알림'}</strong>
        <p className="team-meta"><SeoulDate value={item.happenedAt} /></p>
        <button type="button" className="team-text-button" disabled={action.busy || query.checking}
          onClick={() => void action.run(async signal => {
            try {
              await write('/api/interactions/' + item.id + '/read/' + item.eventId,accountId,signal,{method:'POST'});
              if (!signal.aborted) navigateTo(destination(item));
            } catch (e) { if (!signal.aborted) query.reload(); throw e; }
          })}>{names[item.kind]} 열기</button>
      </li>)}
    </ul> : !error && !query.loading && <p>최근 30일 동안 받은 응원과 채팅이 없어요.</p>}
  </section>;
}
