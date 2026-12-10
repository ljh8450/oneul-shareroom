import { useEffect, useRef, useState } from 'react';
import { addPreparation, hasErrorStatus, isOpenMeeting, isUncertainWrite } from './meetingApi';
import type { Meeting, Preparation, PreparationWrite } from './meetingApi';
import { RequestError } from '../../shared/ui/RequestError';
import { emptyPreparation, missingAssignee, PreparationFields, preparationWrite } from './MeetingFields';
import type { PreparationDraft } from './MeetingFields';
import { TeamApiError } from '../../shared/api/http';
import type { TeamMember } from '../team/teamApi';
import { useTeamAction } from '../../shared/api/useTeamRequests';

type PendingPreparation = { key: string; body: PreparationWrite };

export function MeetingPreparationEditor({ meeting, members, accountId, verified, checkSession, refresh,
    onSaved, onAccessDenied }: {
  meeting: Meeting; members: TeamMember[]; accountId: string; verified: boolean;
  checkSession: () => void; refresh: (signal: AbortSignal) => Promise<Meeting>;
  onSaved: (preparation: Preparation) => void; onAccessDenied: () => void;
}) {
  const [draft, setDraft] = useState<PreparationDraft | null>(null);
  const [retry, setRetry] = useState<PendingPreparation | null>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const title = useRef<HTMLInputElement>(null);
  const retryButton = useRef<HTMLButtonElement>(null);
  const action = useTeamAction(checkSession);
  const open = isOpenMeeting(meeting);
  const showing = draft !== null && (open || retry !== null);
  const missing = draft !== null && missingAssignee(draft, members);

  useEffect(() => {
    if (showing) title.current?.focus();
  }, [showing]);
  useEffect(() => {
    if (retry && !action.busy) retryButton.current?.focus();
  }, [retry, action.busy]);

  function close() {
    setDraft(null);
    setRetry(null);
    action.setError(null);
    requestAnimationFrame(() => trigger.current?.focus());
  }

  function save(request: PendingPreparation) {
    void action.run(async signal => {
      try {
        const saved = await addPreparation(meeting.teamId, meeting.id, accountId, request.body, request.key, signal);
        if (signal.aborted) return;
        onSaved(saved);
        close();
      } catch (error) {
        if (signal.aborted) return;
        if (isUncertainWrite(error) || hasErrorStatus(error, 408, 429)) {
          setRetry(request);
        } else {
          const sessionError = error instanceof TeamApiError && ['CSRF_INVALID', 'AUTH_REQUIRED'].includes(error.code);
          if (!sessionError) setRetry(null);
          if (error instanceof TeamApiError && error.code === 'FORBIDDEN') onAccessDenied();
          if (hasErrorStatus(error, 400, 403, 404, 409)) await refresh(signal).catch(() => {});
        }
        throw error;
      }
    });
  }

  if (!showing || draft === null) {
    if (!open) return draft && <p className="team-message team-error" role="alert">
      {meeting.status === 'CANCELED' ? '회차가 취소되어 준비를 추가할 수 없어요.' : '회차가 마무리되어 준비를 추가할 수 없어요.'}
    </p>;
    return <div className="team-actions">
      <button className="team-secondary" type="button" ref={trigger} disabled={!verified}
        onClick={() => setDraft(emptyPreparation)}>준비 추가</button>
    </div>;
  }

  return <form className="meeting-editor meeting-fields" aria-label="준비 추가" onSubmit={event => {
    event.preventDefault();
    if (!verified || action.busy || (!retry && (missing || !open))) return;
    save(retry ?? { key: crypto.randomUUID(), body: preparationWrite(draft) });
  }}>
    <fieldset className="meeting-plain" disabled={action.busy || retry !== null}>
      <PreparationFields draft={draft} members={members} titleRef={title} onChange={change => {
        setDraft({ ...draft, ...change });
        action.setError(null);
      }} />
    </fieldset>
    {retry && <p className="team-message team-error" role="alert">
      저장 결과를 확인하지 못했어요. 입력한 내용으로 다시 저장하면 중복 없이 결과를 확인할 수 있어요.
    </p>}
    {missing && !retry ? <p className="team-message team-error" role="alert">
      담당자가 팀에서 제외됐어요. 담당자를 다시 선택해 주세요.
    </p> : (!retry || !isUncertainWrite(action.error)) && <RequestError error={action.error} />}
    <div className="team-actions">
      <button className="team-primary" type="submit" ref={retry ? retryButton : null}
        disabled={!verified || action.busy || (!retry && missing)}>
        {action.busy ? '저장 중' : retry ? '다시 저장' : '준비 저장'}
      </button>
      {!retry && <button className="team-secondary" type="button" disabled={action.busy} onClick={close}>입력 닫기</button>}
    </div>
  </form>;
}
