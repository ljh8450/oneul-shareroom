import { useCallback, useEffect, useRef, useState } from 'react';
import {
  getTeam, issueInvite, revokeInvite, revokeMember, TeamApiError, teamErrorMessage,
} from './teamApi';
import type { IssuedInvite, TeamMember } from './teamApi';
import { useTeamAction, useTeamQuery } from './useTeamRequests';
import { navigateTo } from './teamEntry';
import { MeetingOverview } from './MeetingOverview';

type Confirmation =
  | { kind: 'replace' }
  | { kind: 'revoke'; inviteId: string }
  | { kind: 'remove'; member: TeamMember }
  | { kind: 'leave'; member: TeamMember };

const confirmationCopy = {
  replace: { title: '새 초대 링크를 만들까요?', description: '지금 링크는 취소되고 새 링크가 생겨요.', button: '새 링크 발급' },
  revoke: { title: '초대 링크를 취소할까요?', description: '이 링크로 팀에 참여할 수 없게 돼요.', button: '초대 취소' },
  remove: { title: '팀에서 멤버를 제외할까요?', description: '이 멤버는 팀을 더 이상 열 수 없어요.', button: '멤버 제외' },
  leave: { title: '이 팀에서 탈퇴할까요?', description: '다시 참여하려면 팀장의 새 초대가 필요해요.', button: '팀 탈퇴' },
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
      <a className="team-secondary" href="/">팀 목록으로</a>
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
        <a className="team-text-link" href="/">팀 목록으로</a>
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
  const { result, checking, loading, update, reload } = useTeamQuery(read, active, checkSession, true);
  const action = useTeamAction(checkSession);
  const [issued, setIssued] = useState<IssuedInvite | null>(null);
  const [confirmation, setConfirmation] = useState<Confirmation | null>(null);
  const [status, setStatus] = useState('');
  const confirmDialog = useRef<HTMLDialogElement>(null);
  const confirmTrigger = useRef<HTMLElement | null>(null);
  const linkField = useRef<HTMLInputElement>(null);
  const membersHeading = useRef<HTMLHeadingElement>(null);
  const teamVisible = active && !loading && result.kind === 'ready' && !result.refreshFailure;
  const mayConfirm = confirmation !== null && result.kind === 'ready'
    && result.data.team.role === (confirmation.kind === 'leave' ? 'MEMBER' : 'LEADER');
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

  // A refreshed team can have lost its active invite while this tab still holds the old link.
  const activeId = result.kind === 'ready' ? result.data.activeInvitationId : undefined;
  useEffect(() => {
    if (activeId !== undefined) setIssued(previous => previous?.id === activeId ? previous : null);
  }, [activeId]);

  function issue() {
    return action.run(async signal => {
      try {
        const invitation = await issueInvite(accountId, teamId, signal);
        if (signal.aborted) return;
        setIssued(invitation);
        update(team => ({ ...team, activeInvitationId: invitation.id }));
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
    if (!confirmation) return;
    if (confirmation.kind === 'replace') {
      void issue();
      return;
    }
    void action.run(async signal => {
      try {
        if (confirmation.kind === 'revoke') {
          await revokeInvite(accountId, teamId, confirmation.inviteId, signal);
          if (signal.aborted) return;
          update(team => ({ ...team, activeInvitationId: null }));
          setStatus('초대 링크를 취소했어요.');
        } else {
          await revokeMember(accountId, teamId, confirmation.member.membershipId, signal);
          if (signal.aborted) return;
          if (confirmation.kind === 'leave') {
            navigateTo('/');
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

  if (result.kind === 'loading') return <p role="status">팀을 불러오고 있어요.</p>;
  if (result.kind === 'error') {
    if (result.error instanceof TeamApiError && result.error.status === 404) return <TeamUnavailable />;
    return <TeamLoadError error={result.error} retry={reload} />;
  }

  const { team, members, activeInvitationId } = result.data;
  const invite = issued && issued.id === activeInvitationId ? issued : null;
  const self = members.find(member => member.accountId === accountId);
  const dialog = confirmation && mayConfirm ? confirmationCopy[confirmation.kind] : null;

  const content = (
    <>
      <a className="team-text-link team-back" href="/">‹ 내 팀</a>
      <div className="team-page-heading">
        <div>
          <h1>{team.name}</h1>
        </div>
        <span className="team-role">{team.role === 'LEADER' ? '팀장' : '멤버'}</span>
      </div>
      {status && <p className="team-message" role="status">{status}</p>}
      {action.error != null && !confirmation && <p className="team-message team-error" role="alert">{teamErrorMessage(action.error)}</p>}
      <MeetingOverview key={team.role} data={result.data} accountId={accountId} active={teamVisible}
        checkSession={checkSession} reloadTeam={reload} />
      <div className="team-detail-grid">
        <section className="team-card" aria-labelledby="team-members">
          <h2 id="team-members" ref={membersHeading} tabIndex={-1}>팀 멤버</h2>
          <ul className="team-rows">
            {members.map(member => (
              <li className="team-row" key={member.membershipId}>
                <strong>{member.displayName}{member.accountId === accountId && <small>나</small>}</strong>
                <span className="team-role">{member.role === 'LEADER' ? '팀장' : '멤버'}</span>
                {team.role === 'LEADER' && member.role !== 'LEADER' && (
                  <button className="team-text-button team-danger-text" type="button" disabled={action.busy}
                    aria-label={member.displayName + ' 멤버 제외'} onClick={() => ask({ kind: 'remove', member })}>
                    제외
                  </button>
                )}
              </li>
            ))}
          </ul>
          {team.role === 'MEMBER' && self && (
            <button className="team-text-button team-danger-text team-leave" type="button" disabled={action.busy}
              onClick={() => ask({ kind: 'leave', member: self })}>팀 탈퇴</button>
          )}
        </section>
        {team.role === 'LEADER' && (
          <section className="team-card" aria-labelledby="team-invites">
            <h2 id="team-invites">초대 링크</h2>
            <p>발급한 링크로 24시간 안에 한 명이 참여할 수 있어요.</p>
            {invite ? (
              <div className="team-invite-field">
                <label htmlFor="team-invite-link">공유할 초대 링크</label>
                <div className="team-copy">
                  <input id="team-invite-link" ref={linkField} value={invite.inviteUrl} readOnly spellCheck={false} />
                  <button className="team-secondary" type="button" disabled={action.busy}
                    onClick={() => void copyInvite(invite)}>링크 복사</button>
                </div>
                <p className="team-meta">서울 기준 <time dateTime={invite.expiresAt}>{inviteTime.format(new Date(invite.expiresAt))}</time>까지</p>
              </div>
            ) : activeInvitationId && <p className="team-meta">발급된 초대가 있어요. 링크가 필요하면 새로 발급하세요.</p>}
            <div className="team-actions">
              <button className="team-primary" type="button" disabled={action.busy}
                onClick={() => activeInvitationId ? ask({ kind: 'replace' }) : void issue()}>
                {action.busy && !confirmation ? '발급 중' : activeInvitationId ? '새 링크 발급' : '초대 링크 발급'}
              </button>
              {activeInvitationId && (
                <button className="team-secondary" type="button" disabled={action.busy}
                  onClick={() => ask({ kind: 'revoke', inviteId: activeInvitationId })}>초대 취소</button>
              )}
            </div>
          </section>
        )}
      </div>
      {dialog && (
        <dialog className="team-dialog" ref={confirmDialog} aria-labelledby="team-confirmation"
          aria-describedby="team-confirmation-description" onCancel={event => {
            event.preventDefault();
            if (!action.busy) setConfirmation(null);
          }}>
          <h2 id="team-confirmation">{dialog.title}</h2>
          <p id="team-confirmation-description">
            {confirmation?.kind === 'remove' && <strong>{confirmation.member.displayName} 님. </strong>}
            {dialog.description}
          </p>
          {action.error != null && <p className="team-message team-error" role="alert">{teamErrorMessage(action.error)}</p>}
          <div className="team-actions">
            <button className="team-secondary" type="button" disabled={action.busy} autoFocus
              onClick={() => setConfirmation(null)}>돌아가기</button>
            <button className={confirmation?.kind === 'replace' ? 'team-primary' : 'team-danger'} type="button"
              disabled={action.busy} onClick={confirm}>{action.busy ? '처리 중' : dialog.button}</button>
          </div>
        </dialog>
      )}
    </>
  );

  return <>
    {loading ? <p role="status">팀을 불러오고 있어요.</p>
      : !checking && result.refreshFailure && <TeamLoadError error={result.refreshFailure.error} retry={reload} />}
    <div hidden={!teamVisible}>{content}</div>
  </>;
}
