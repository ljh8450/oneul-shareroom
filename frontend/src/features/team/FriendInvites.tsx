import { useCallback, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { RequestError } from '../../shared/ui/RequestError';
import { teamPath } from '../../teamEntry';
import { readTeamJson, TeamApiError } from '../../shared/api/http';
import { acceptFriendInvite, teamApiPath } from './teamApi';
import './friend-invites.css';

type Invitee = { id: string; displayName: string; note: string | null; member: boolean };
type Account = { accountId: string; checkSession: () => void };

export function FriendPicker({ accountId, checkSession, teamId, pending, disabled, choose }: Account & {
  teamId: string; pending?: string | null; disabled: boolean; choose: (friend: Invitee) => void;
}) {
  const [open, setOpen] = useState(false);
  const [filter, setFilter] = useState('');
  const read = useCallback(async (signal: AbortSignal) => {
    const data = await readTeamJson<{ viewer: string; items: Invitee[] }>(teamApiPath(teamId) + '/invitees', signal);
    if (data.viewer !== accountId) throw new TeamApiError(401, 'AUTH_REQUIRED');
    return data;
  }, [teamId, accountId]);
  const { result, reload, checking } = useTeamQuery(read, open, checkSession);
  const friends = result.kind === 'ready' ? result.data.items : [];
  const matching = friends.filter(f => (f.displayName + ' ' + (f.note ?? '')).toLowerCase()
    .includes(filter.trim().toLowerCase()));
  return <div className="friend-picker">
    <button type="button" className="team-secondary" aria-expanded={open} disabled={disabled}
      onClick={() => { setOpen(!open); setFilter(''); }}>
      {!open && <MobileIcon name="addFriend" />}{open ? '친구 목록 닫기' : '친구 초대'}
    </button>
    {open && <>
      {result.kind === 'loading' && <p role="status">친구 목록을 불러오고 있어요.</p>}
      {result.kind === 'error' && <>
        <RequestError error={result.error} />
        <button type="button" className="team-secondary" onClick={reload}>다시 시도</button>
      </>}
      {result.kind === 'ready' && (!friends.length
        ? <p>초대할 친구가 없어요. <a className="team-text-link" href="/friends">친구 추가하기</a></p>
        : <>
          <p className="team-meta">친구 채팅으로 초대장을 보내요.</p>
          {(friends.length > 5 || filter) && <input type="search" placeholder="이름이나 내 메모로 찾기"
            aria-label="초대할 친구 검색" value={filter} onChange={e => setFilter(e.target.value)} />}
          {!matching.length && <p role="status">일치하는 친구가 없어요.</p>}
          <ul aria-label="초대할 친구">{matching.map(f => <li key={f.id}>
            <span className="team-initial" aria-hidden="true">{[...f.displayName][0]}</span>
            <span><strong>{f.displayName}</strong>{f.note && <small id={'invite-note-' + f.id}>{f.note}</small>}</span>
            {f.member ? <small>참여 중</small> : f.id === pending ? <small>수락 대기</small> :
              <button className="team-secondary" type="button" disabled={disabled || checking}
                aria-describedby={f.note ? 'invite-note-' + f.id : undefined}
                aria-label={f.displayName + ' 초대'} onClick={() => choose(f)}>초대</button>}
          </li>)}</ul>
        </>)}
    </>}
  </div>;
}

const statusText = { PENDING: '수락 대기 중 · 24시간 이내', ACCEPTED: '수락한 초대', REVOKED: '취소된 초대', EXPIRED: '만료된 초대' };
export type InvitationStatus = keyof typeof statusText;

export function TeamInvitationCard({ accountId, checkSession, id, body, mine, status }: Account & {
  id: string; body: string; mine: boolean; status: InvitationStatus;
}) {
  const action = useTeamAction(checkSession);
  const [joined, setJoined] = useState('');
  return <div className="chat-invitation">
    <span><MobileIcon name="team" />팀 초대</span>
    <strong>{body}</strong>
    {joined ? <a className="team-primary" href={teamPath(joined)}>참여한 팀 열기</a>
      : status === 'PENDING' && !mine ? <>
        <small>보낸 시각부터 24시간 동안 유효해요.</small>
        <button type="button" className="team-primary" disabled={action.busy}
          onClick={() => void action.run(async signal => {
            const team = await acceptFriendInvite(accountId, id, signal);
            if (!signal.aborted) setJoined(team.id);
          })}>초대 수락</button>
        <RequestError error={action.error}/>
      </> : <small>{statusText[status]}</small>}
  </div>;
}
