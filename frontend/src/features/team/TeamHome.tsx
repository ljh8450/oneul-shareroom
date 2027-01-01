import { InstantCall } from '../meeting/live/InstantCall';
import { CommunityEntry } from '../community/CommunityEntry';
import { InviteCode } from '../../shared/ui/InviteCode';
import { TeamBoard } from './TeamBoard';
import { TeamDirectory } from './TeamDirectory';
import { FriendPicker } from './FriendInvites';
import { ChatButton, ChatDock, Room } from '../chat/Chat';
import { OnFirstView, useMobileViews } from '../../shared/ui/useMobileViews';
import { useCallback, useEffect, useRef, useState } from 'react';
import { changePosition, changeTeamName, getTeam, inviteFriend, issueInvite, revokeInvite, revokeMember, transferTeamLeader } from './teamApi';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import type { IssuedInvite, TeamMember } from './teamApi';
import { usePageQuery, useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { cheersFragment, navigateTo } from '../../teamEntry';
import { MeetingOverview } from '../meeting/MeetingOverview';
import { AttachmentPanel } from '../meeting/AttachmentPanel';
import { TeamHistory } from '../meeting/TeamHistory';
import { TeamTemplateLibrary } from '../meeting/TeamTemplates';
import { TeamNoticeSettings } from '../notice/TeamNoticeSettings';
import { TeamNotices } from '../notice/TeamNotices';
import { LeaderReviews } from '../support/LeaderReviews';
import { getEntitlement } from '../entitlement/entitlementApi';
import { EntitlementSummary, TeamAudit } from '../entitlement/TeamEntitlement';
import { TeamBillingPanel } from '../billing/TeamBillingPanel';
import { RequestError } from '../../shared/ui/RequestError';
import './teamSections.css';

type Confirmation =
  | { kind: 'replace'; replacing: string }
  | { kind: 'friend'; friendshipId: string; name: string; note: string | null; replacing: string | null; key: string }
  | { kind: 'revoke'; inviteId: string }
  | { kind: 'remove'; member: TeamMember }
  | { kind: 'leave'; member: TeamMember }
  | { kind: 'transfer'; member: TeamMember; key: string };

const confirmationCopy = {
  replace: { title: '새 초대 링크를 만들까요?', description: '기존 초대는 취소되고 새 링크와 QR 코드가 생겨요.', button: '새 링크 발급' },
  friend: { title: '친구에게 초대장을 보낼까요?', description: '친구 채팅에서 24시간 안에 수락할 수 있어요.', button: '초대장 보내기' },
  revoke: { title: '초대를 취소할까요?', description: '이 초대로 팀에 참여할 수 없게 돼요.', button: '초대 취소' },
  remove: { title: '팀에서 멤버를 제외할까요?', description: '이 멤버는 팀을 더 이상 열 수 없어요.', button: '멤버 제외' },
  leave: { title: '이 팀에서 탈퇴할까요?', description: '다시 참여하려면 팀장의 새 초대가 필요해요.', button: '팀 탈퇴' },
  transfer: { title: '팀장을 위임할까요?', description: '선택한 멤버가 팀장이 되고, 나는 일반 멤버로 남아요.', button: '팀장 위임 확정' },
};

const inviteTime = new Intl.DateTimeFormat('ko-KR', {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'Asia/Seoul',
});

export function TeamUnavailable() {
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => { heading.current?.focus(); }, []);
  return (
    <section className="team-card">
      <h1 ref={heading} tabIndex={-1}>팀을 열 수 없어요</h1>
      <p>현재 계정으로 열 수 있는 팀을 목록에서 확인하세요.</p>
      <a className="team-secondary" href="/teams">팀 목록으로</a>
    </section>
  );
}

function TeamLoadError({ error, retry }: { error: unknown; retry: () => void }) {
  return (
    <section className="team-card">
      <h1>팀을 불러오지 못했어요</h1>
      <p role="alert">{teamErrorMessage(error)}</p>
      <div className="team-actions">
        <button className="team-secondary" type="button" onClick={retry}>다시 시도</button>
        <a className="team-text-link" href="/teams">팀 목록으로</a>
      </div>
    </section>
  );
}

export function TeamHome({ teamId, accountId, active, checkSession }: {
  teamId: string;
  accountId: string;
  active: boolean;
  checkSession: () => void;
}) {
  const read = useCallback((signal: AbortSignal) => getTeam(teamId, signal), [teamId]);
  const { result, checking, loading, update, reload } = usePageQuery(read, active, checkSession, true);
  const action = useTeamAction(checkSession);
  const [issued, setIssued] = useState<IssuedInvite | null>(null);
  const [chatOpen, setChatOpen] = useState(location.hash === '#team-chat');
  const [confirmation, setConfirmation] = useState<Confirmation | null>(null);
  const [status, setStatus] = useState('');
  const [nameDraft, setNameDraft] = useState<string | null>(null);
  const [targetId, setTargetId] = useState('');
  const confirmDialog = useRef<HTMLDialogElement>(null);
  const confirmTrigger = useRef<HTMLElement | null>(null);
  const linkField = useRef<HTMLInputElement>(null);
  const membersHeading = useRef<HTMLHeadingElement>(null);
  const teamVisible = active && !loading && result.kind === 'ready' && !result.refreshFailure;
  const readEntitlement = useCallback((signal: AbortSignal) => getEntitlement(teamId, signal), [teamId]);
  const access = useTeamQuery(readEntitlement, teamVisible, checkSession, true);
  const entitlement = access.result.kind === 'ready' ? access.result.data : null;
  const transferTarget = confirmation?.kind === 'transfer' && result.kind === 'ready'
    ? result.data.members.find(member => member.membershipId === confirmation.member.membershipId && member.role === 'MEMBER')
    : undefined;
  const mayConfirm = confirmation !== null && result.kind === 'ready'
    && result.data.team.role === (confirmation.kind === 'leave' ? 'MEMBER' : 'LEADER')
    && (confirmation.kind !== 'transfer' || Boolean(transferTarget));
  const dialogAvailable = teamVisible && !checking && mayConfirm;

  useEffect(() => {
    if (!dialogAvailable) return;
    const dialog = confirmDialog.current;
    dialog?.showModal();
    return () => {
      dialog?.close();
      const trigger = confirmTrigger.current;
      if (trigger?.isConnected) trigger.focus();
      else membersHeading.current?.focus();
    };
  }, [dialogAvailable]);

  useEffect(() => {
    if (confirmation?.kind === 'transfer' && teamVisible && !checking && !mayConfirm && !action.busy) {
      setConfirmation(null);
      setTargetId('');
      setStatus('팀 정보가 바뀌었어요. 최신 멤버 목록을 확인해 주세요.');
    }
  }, [confirmation, teamVisible, checking, mayConfirm, action.busy]);

  // A refreshed team can have lost its active invite while this tab still holds the old link.
  const activeId = result.kind === 'ready' ? result.data.activeInvitationId : undefined;
  useEffect(() => {
    if (activeId !== undefined) setIssued(previous => previous?.id === activeId ? previous : null);
  }, [activeId]);

  useEffect(() => {
    if (!issued) return;
    const remaining = Date.parse(issued.expiresAt) - Date.now();
    if (!Number.isFinite(remaining) || remaining > 2147483647) return;
    const timeout = window.setTimeout(() => {
      setIssued(null);
      setStatus('초대 시간이 지났어요. 새 초대를 발급해 주세요.');
      reload();
    }, Math.max(0, remaining));
    return () => window.clearTimeout(timeout);
  }, [issued, reload]);

  function issue(replacing: string | null) {
    return action.run(async signal => {
      try {
        const invitation = await issueInvite(accountId, teamId, replacing, signal);
        if (signal.aborted) return;
        setIssued(invitation);
        update(team => ({ ...team, activeInvitationId: invitation.id, invitedFriendshipId: null, invitedFriendName: null }));
        reload();
        setConfirmation(null);
        setStatus('새 초대 링크를 만들었어요.');
      } catch (error) {
        if (!signal.aborted) {
          setConfirmation(null);
          reload();
        }
        throw error;
      }
    });
  }

  function confirm() {
    if (!confirmation || !dialogAvailable) return;
    if (confirmation.kind === 'replace') {
      void issue(confirmation.replacing);
      return;
    }
    void action.run(async signal => {
      try {
        if (confirmation.kind === 'friend') {
          await inviteFriend(accountId, teamId, confirmation.friendshipId, confirmation.replacing, confirmation.key, signal);
          if (signal.aborted) return;
          setIssued(null);
          setStatus(confirmation.name + ' 님에게 팀 초대장을 보냈어요.');
          reload();
        } else if (confirmation.kind === 'revoke') {
          await revokeInvite(accountId, teamId, confirmation.inviteId, signal);
          if (signal.aborted) return;
          update(team => ({ ...team, activeInvitationId: null, invitedFriendName: null, invitedFriendshipId: null }));
          setStatus(result.kind === 'ready' && result.data.invitedFriendName ? '친구 초대를 취소했어요.' : '초대 링크를 취소했어요.');
        } else if (confirmation.kind === 'transfer') {
          const saved = await transferTeamLeader(accountId, teamId, confirmation.member.membershipId, confirmation.key, signal);
          if (signal.aborted) return;
          update(() => saved);
          setTargetId('');
          setNameDraft(null);
          setStatus('팀장 위임을 완료했어요.');
          setTransferred(true);
          requestAnimationFrame(() => membersHeading.current?.focus());
        } else {
          await revokeMember(accountId, teamId, confirmation.member.membershipId, signal);
          if (signal.aborted) return;
          if (confirmation.kind === 'leave') {
            navigateTo('/teams');
            return;
          }
          update(team => ({ ...team, members: team.members.filter(
            member => member.membershipId !== confirmation.member.membershipId,
          ) }));
          setStatus('멤버를 제외했어요.');
        }
        setConfirmation(null);
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError && [403, 404, 409].includes(error.status)) {
          if (confirmation.kind === 'transfer') setTargetId('');
          setConfirmation(null);
          reload();
        }
        throw error;
      }
    });
  }

  async function copyInvite(invitation: IssuedInvite) {
    try {
      await navigator.clipboard.writeText(invitation.inviteUrl);
      setStatus('초대 링크를 복사했어요.');
    } catch {
      linkField.current?.focus();
      linkField.current?.select();
      setStatus('초대 링크를 선택했어요. 직접 복사해 주세요.');
    }
  }

  function ask(next: Confirmation) {
    action.setError(null);
    confirmTrigger.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    setConfirmation(next);
  }

  const leaderView = result.kind === 'ready' && result.data.team.role === 'LEADER';
  const [editingPosition, setEditingPosition] = useState('');
  const [position, setPosition] = useState('');
  const [transferred, setTransferred] = useState(false);
  const [expanded, setExpanded] = useState(false);
  const initialView = location.hash === '#team-reminders' ? '알림 설정'
    : cheersFragment.test(location.hash) ? '업무·응원'
    : leaderView && location.hash === '#team-notices' ? '공지'
    : leaderView && location.hash === '#team-invites' ? '초대'
    : leaderView && location.hash === '#team-settings' ? '팀 설정'
    : !leaderView && transferred ? '멤버' : '회차';
  const views = useMobileViews(initialView, location.hash + leaderView);
  if (result.kind === 'loading') return <p role="status">팀을 불러오고 있어요.</p>;
  if (result.kind === 'error') {
    if (result.error instanceof TeamApiError && result.error.status === 404) return <TeamUnavailable />;
    return <TeamLoadError error={result.error} retry={reload} />;
  }

  const { team, members, activeInvitationId, invitedFriendshipId, invitedFriendName } = result.data;
  const invite = issued && issued.id === activeInvitationId ? issued : null;
  const self = members.find(member => member.accountId === accountId);
  const eligible = members.filter(member => member.role === 'MEMBER');
  const selected = eligible.find(member => member.membershipId === targetId);
  const name = (nameDraft ?? team.name).trim();
  const dialog = confirmation && mayConfirm ? confirmationCopy[confirmation.kind] : null;

  const memberLabel = (member: TeamMember) => member.displayName;

  const content = (
    <>
      <div className="team-page-heading chat-heading team-hub-top">
        <a className="team-text-link team-back" href="/teams">‹ 내 팀</a>
        <div className="chat-heading-title">
          <h1>{team.name}</h1>
          <span className="team-role">{team.role === 'LEADER' ? '팀장' : '멤버'}</span>
        </div>
        {self && <div className="team-hub-actions">
          <ChatButton label="팀 채팅" open={() => setChatOpen(true)}/>
          <InstantCall title="팀 바로 통화" room={'/api/teams/' + teamId} {...{accountId,checkSession}}
            peerName={id => members.find(member => member.membershipId === id)?.displayName ?? '팀 멤버'} />
        </div>}
      </div>
      {self && chatOpen && teamVisible && <ChatDock label="팀 채팅" close={() => setChatOpen(false)}>
        <Room space="팀 채팅" title={team.name} audience={'팀원 ' + members.length + '명 · 모든 회차에 공통인 대화'}
          path={'/api/teams/' + teamId + '/chat'} {...{accountId,checkSession}} close={() => setChatOpen(false)} />
      </ChatDock>}
      {views.navigation('팀 보기', [
        ['회차', ['회차', '지난 회차', ...(leaderView ? ['공지'] : [])]],
        '업무·응원',
        ['자료', ['자료', '팀 파일', '양식', ...(entitlement?.searchEnabled ? ['자료 검색'] : [])]],
        ['멤버', ['멤버', ...(leaderView ? ['초대', '검토'] : [])]],
        ['설정', ['알림 설정', ...(leaderView ? ['팀 설정', '이용 범위', '결제', ...(entitlement?.auditHistoryEnabled ? ['이력'] : [])] : [])]],
      ], {
        shortcuts: true, onChange: () => setStatus(''),
        layoutControl: <button type="button" className="team-section-mode" aria-expanded={expanded}
          onClick={() => {
            setExpanded(!expanded);
            if (expanded) views.goTo(views.current);
          }}>
          <svg aria-hidden="true" viewBox="0 0 20 20" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.6">
            <rect x="2" y="3" width="16" height={expanded ? 14 : 5} rx="1.5" />
            {!expanded && <rect x="2" y="12" width="16" height="5" rx="1.5" />}
          </svg>
          {expanded ? '선택만 보기' : '전체 펼쳐 보기'}
        </button>,
      })}
      {status && <p className="team-message" role="status">{status}</p>}
      {action.error != null && !confirmation && <p className="team-message team-error" role="alert">{teamErrorMessage(action.error)}</p>}
      <MeetingOverview views={views} key={team.role} data={result.data} accountId={accountId} active={teamVisible}
        checkSession={checkSession} reloadTeam={reload} />
      <div className="view-panel" {...views.panel('업무·응원')}>
        <TeamBoard key={teamId + accountId} {...{teamId,accountId,members,memberLabel,checkSession}} active={teamVisible} />
      </div>
      <div className="view-panel" {...views.panel('자료 검색')}>
        {entitlement?.searchEnabled ? <TeamHistory teamId={teamId} verified={teamVisible && !checking && !access.checking}
          checkSession={checkSession} /> : entitlement && <section className="team-card">
          <h2>팀 자료 검색</h2><p className="team-meta">현재 이용 범위에서는 자료 검색을 사용할 수 없어요.</p>
        </section>}
      </div>
      <div className="view-panel" {...views.panel('이용 범위')}>
        {team.role === 'LEADER' && <section className="team-card">
          <h2>팀 이용 범위</h2>
          {entitlement && <EntitlementSummary access={entitlement} />}
          {access.result.kind === 'error' && <><RequestError error={access.result.error} />
            <button className="team-secondary" type="button" onClick={access.reload}>다시 시도</button></>}
        </section>}
      </div>
      <div className="view-panel" {...views.panel('결제')}>
        {team.role === 'LEADER' && teamVisible && <TeamBillingPanel key={teamId + accountId} teamId={teamId}
          accountId={accountId} checkSession={checkSession} refreshAccess={access.reload} />}
      </div>
      <div className="view-panel" {...views.panel('이력')}>
        {team.role === 'LEADER' && entitlement?.auditHistoryEnabled && <TeamAudit teamId={teamId}
          active={teamVisible && !checking && !access.checking} checkSession={checkSession} />}
      </div>
      <div className="view-panel" {...views.panel('알림 설정')}>
        <TeamNoticeSettings key={team.id + team.role} teamId={teamId} accountId={accountId} role={team.role}
          active={teamVisible} checkSession={checkSession} />
      </div>
      <div className="view-panel" {...views.panel('공지')}>
        {team.role === 'LEADER' && <TeamNotices teamId={teamId} accountId={accountId} members={members}
          verified={teamVisible && !checking} checkSession={checkSession} />}
      </div>
      <div className="view-panel" {...views.panel('검토')}>
        {team.role === 'LEADER' && <LeaderReviews teamId={teamId} accountId={accountId}
          verified={teamVisible && !checking} checkSession={checkSession} />}
      </div>
      <div className="view-panel" {...views.panel('양식')}>
        <OnFirstView key={teamId + team.role} selected={views.current === '양식'}>
          <TeamTemplateLibrary teamId={teamId} leader={team.role === 'LEADER'}
            accountId={accountId} verified={teamVisible && !checking} checkSession={checkSession} />
        </OnFirstView>
      </div>
      <div className="view-panel" {...views.panel('팀 파일')}>
        <OnFirstView key={teamId + team.role} selected={views.current === '팀 파일'}>
          <AttachmentPanel context={{ kind: 'team', teamId }} accountId={accountId}
            verified={teamVisible && !checking} pageChecking={checking} checkSession={checkSession} />
        </OnFirstView>
      </div>
      <div className="team-detail-grid" {...views.panel('멤버', '초대')}>
        <section className="team-card" {...views.panel('멤버')} aria-labelledby="team-members">
          <h2 id="team-members" ref={membersHeading} tabIndex={-1}>팀 멤버
            <span className="directory-count">{members.length}</span>
          </h2>
          <TeamDirectory label="멤버" items={members} name={memberLabel}>
            {member => (
              <li className="team-row member-row" key={member.membershipId}>
                <strong>{memberLabel(member)}{member.accountId === accountId && <small>나</small>}</strong>
                <span className="team-role">{member.role === 'LEADER' ? '팀장' : '멤버'}</span>
                {team.role === 'LEADER' && <button type="button" className="team-text-button"
                  aria-label={memberLabel(member) + ' 직책 편집'} disabled={action.busy}
                  onClick={() => { setEditingPosition(member.membershipId); setPosition(member.positionLabel ?? ''); }}>직책</button>}
                {team.role === 'LEADER' && member.role !== 'LEADER' && (
                  <button className="team-text-button team-danger-text" type="button" disabled={action.busy}
                    aria-label={memberLabel(member) + ' 멤버 제외'} onClick={() => ask({ kind: 'remove', member })}>
                    제외
                  </button>
                )}
                {team.role === 'LEADER' && editingPosition === member.membershipId &&
                  <form className="position-form" onSubmit={event => {
                    event.preventDefault();
                    if (checking) return;
                    void action.run(async signal => {
                      await changePosition(accountId, teamId, member.membershipId, position.trim() || null, signal);
                      if (signal.aborted) return;
                      setEditingPosition('');
                      setStatus('직책을 저장했어요.');
                      reload();
                    });
                  }}>
                    <label>직책 또는 담당 (선택)<input maxLength={24} placeholder="예) 발표 담당" value={position}
                      disabled={action.busy} onChange={e => setPosition(e.target.value)} /></label>
                    <small>팀원에게 표시돼요. 팀장 권한은 바뀌지 않아요.</small>
                    <div className="team-actions">
                      <button className="team-primary" disabled={action.busy || checking}>직책 저장</button>
                      <button className="team-secondary" type="button" onClick={() => setEditingPosition('')}>취소</button>
                    </div>
                  </form>}
              </li>
            )}
          </TeamDirectory>
          {team.role === 'MEMBER' && self && (
            <button className="team-text-button team-danger-text team-leave" type="button" disabled={action.busy}
              onClick={() => ask({ kind: 'leave', member: self })}>팀 탈퇴</button>
          )}
        </section>
        {team.role === 'LEADER' && (
          <section className="team-card" {...views.panel('초대')} aria-labelledby="team-invites">
            <h2 id="team-invites">팀 초대</h2>
            <CommunityEntry from="leader" {...{accountId, checkSession, teamId}} />
            {invitedFriendName && <p className="team-message">{invitedFriendName} 님이 초대를 수락하면 팀에 참여해요.</p>}
            <FriendPicker key={teamId + activeInvitationId + members.length} {...{ accountId, checkSession, teamId }}
              pending={invitedFriendshipId} disabled={checking || action.busy}
              choose={friend => ask({ kind: 'friend', friendshipId: friend.id, name: friend.displayName, note: friend.note,
                replacing: activeInvitationId, key: crypto.randomUUID() })} />
            <h3>QR 코드와 링크</h3>
            <p>QR 코드를 스캔하거나 링크를 열면 24시간 안에 한 명이 참여할 수 있어요.</p>
            {invite ? (
              <div className="team-invite-field">
                <InviteCode canvas value={invite.inviteUrl} size={256} marginSize={4} level="M"
                  role="img" aria-label="팀 초대 QR 코드" style={{ maxWidth:'100%', height:'auto', margin:'0 auto', display:'block' }} />
                <p className="team-meta">초대할 분에게만 코드를 보여 주세요. 휴대폰 카메라로 스캔하면 돼요.</p>
                <label htmlFor="team-invite-link">공유할 초대 링크</label>
                <div className="team-copy">
                  <input id="team-invite-link" ref={linkField} value={invite.inviteUrl} readOnly spellCheck={false} />
                  <button className="team-secondary" type="button" disabled={action.busy}
                    onClick={() => void copyInvite(invite)}>링크 복사</button>
                </div>
                <p className="team-meta">서울 기준 <time dateTime={invite.expiresAt}>{inviteTime.format(new Date(invite.expiresAt))}</time>까지</p>
              </div>
            ) : activeInvitationId && !invitedFriendshipId && <p className="team-meta">발급된 초대가 있어요. 링크가 필요하면 새로 발급하세요.</p>}
            <div className="team-actions">
              <button className="team-primary" type="button" disabled={action.busy || checking}
                onClick={() => activeInvitationId ? ask({ kind: 'replace', replacing: activeInvitationId }) : void issue(null)}>
                {invitedFriendshipId ? '링크 초대로 변경' : activeInvitationId ? '새 링크 발급 · QR 교체' : '초대 링크 발급 · QR 보기'}
              </button>
              {activeInvitationId && (
                <button className="team-secondary" type="button" disabled={action.busy}
                  onClick={() => ask({ kind: 'revoke', inviteId: activeInvitationId })}>초대 취소</button>
              )}
            </div>
          </section>
        )}
      </div>
      {team.role === 'LEADER' && <section className="team-card team-settings" {...views.panel('팀 설정')} aria-labelledby="team-settings-heading">
        <h2 id="team-settings-heading">팀 설정</h2>
        <form onSubmit={event => {
          event.preventDefault();
          if (checking) return;
          setStatus('');
          void action.run(async signal => {
            try {
              const saved = await changeTeamName(accountId, teamId, name, signal);
              if (signal.aborted) return;
              update(data => ({ ...data, team: saved }));
              setNameDraft(null);
              setStatus('팀 이름을 저장했어요.');
            } catch (error) {
              if (!signal.aborted && error instanceof TeamApiError && [403, 404].includes(error.status)) reload();
              throw error;
            }
          });
        }}>
          <label htmlFor="team-settings-name">팀 이름</label>
          <input id="team-settings-name" required value={nameDraft ?? team.name} disabled={action.busy}
            onChange={event => setNameDraft(event.target.value)} />
          <div className="team-actions">
            <button className="team-primary" type="submit"
              disabled={checking || action.busy || !name || [...name].length > 80 || name === team.name}>팀 이름 저장</button>
          </div>
        </form>
        {eligible.length ? <form onSubmit={event => {
          event.preventDefault();
          if (selected && !checking) {
            setStatus('');
            ask({ kind: 'transfer', member: selected, key: crypto.randomUUID() });
          }
        }}>
          <label htmlFor="team-settings-leader">다음 팀장</label>
          <select id="team-settings-leader" value={selected?.membershipId ?? ''} disabled={action.busy}
            onChange={event => setTargetId(event.target.value)} required>
            <option value="">멤버 선택</option>
            {eligible.map(member => <option key={member.membershipId} value={member.membershipId}>
              {memberLabel(member)}
            </option>)}
          </select>
          <div className="team-actions">
            <button type="submit" className="team-secondary" disabled={checking || action.busy || !selected}>위임 내용 확인</button>
          </div>
        </form> : <p className="team-meta">함께 참여 중인 멤버가 있으면 팀장을 위임할 수 있어요.</p>}
      </section>}
      {dialog && (
        <dialog className="team-dialog" ref={confirmDialog} aria-labelledby="team-confirmation"
          aria-describedby="team-confirmation-description" onCancel={event => {
            event.preventDefault();
            if (!action.busy) setConfirmation(null);
          }}>
          <h2 id="team-confirmation">{dialog.title}</h2>
          <p id="team-confirmation-description">
            {confirmation?.kind === 'remove' && <strong>{memberLabel(confirmation.member)} 님. </strong>}
            {confirmation?.kind === 'friend' && <>
              <strong className="invite-summary">{confirmation.name} 님을 ‘{team.name}’에 초대해요. </strong>
              {confirmation.note && <small className="invite-confirm-note">나만 보는 메모 · {confirmation.note}</small>}
              {confirmation.replacing && <strong>{invitedFriendName
                ? invitedFriendName + ' 님에게 보낸 초대는 취소돼요. ' : '기존 QR 코드와 링크는 취소돼요. '}</strong>}
            </>}
            {transferTarget && <strong>{memberLabel(transferTarget)} 님에게 위임합니다. </strong>}
            {dialog.description}
          </p>
          {action.error != null && <p className="team-message team-error" role="alert">{teamErrorMessage(action.error)}</p>}
          <div className="team-actions">
            <button className="team-secondary" type="button" disabled={action.busy} autoFocus
              onClick={() => setConfirmation(null)}>돌아가기</button>
            <button className={confirmation?.kind === 'replace' || confirmation?.kind === 'friend' ? 'team-primary' : 'team-danger'} type="button"
              disabled={action.busy} onClick={confirm}>{action.busy ? '처리 중' : dialog.button}</button>
          </div>
        </dialog>
      )}
    </>
  );

  return <>
    {loading ? <p role="status">팀을 불러오고 있어요.</p>
      : !checking && result.refreshFailure && <TeamLoadError error={result.refreshFailure.error} retry={reload} />}
    <div className="team-hub" data-grouped={!expanded || undefined} hidden={!teamVisible}>{content}</div>
  </>;
}
