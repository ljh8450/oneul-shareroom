import { useRef, useState } from 'react';
import { editPreparation, hasErrorStatus, isUncertainWrite, revokePreparation } from './meetingApi';
import type { Meeting, Preparation } from './meetingApi';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { RequestError } from '../../shared/ui/RequestError';
import { toInputTime } from '../../shared/ui/SeoulDate';
import { missingAssignee, PreparationFields, preparationWrite } from './MeetingFields';
import type { PreparationDraft } from './MeetingFields';
import type { TeamMember } from '../team/teamApi';
import { useTeamAction } from '../../shared/api/useTeamRequests';

export function MeetingPreparationChanges({ item, meeting, accountId, members, verified, checkSession,
    refresh, recheck, onSaved, onRevoked }: {
  item: Preparation; meeting: Meeting; accountId: string; members: TeamMember[]; verified: boolean;
  checkSession: () => void; refresh: (signal: AbortSignal) => Promise<Meeting>;
  recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
  onSaved: (item: Preparation) => void; onRevoked: (id: string) => void;
}) {
  const [editor, setEditor] = useState<{ version: number; draft: PreparationDraft } | null>(null);
  const [asking, setAsking] = useState<number | null>(null);
  const action = useTeamAction(checkSession);
  const editTrigger = useRef<HTMLButtonElement>(null);
  const { teamId, id } = meeting;

  function openEditor() {
    action.setError(null);
    setEditor({ version: item.version, draft: {
      title: item.title, assignee: item.assigneeMembershipId ?? '', dueKind: item.dueKind, due: toInputTime(item.fixedDueAt),
    } });
  }

  function closeEditor() {
    setEditor(null);
    requestAnimationFrame(() => editTrigger.current?.focus());
  }

  async function recover(error: unknown, signal: AbortSignal) {
    if (hasErrorStatus(error, 409, 404) || isUncertainWrite(error)) await refresh(signal).catch(() => {});
    else await recheck(error, signal);
  }

  return <>
    {!editor && <div className="meeting-inline-actions">
      <button type="button" ref={editTrigger} className="team-text-button" disabled={!verified}
        aria-label={item.title + ' 준비 편집'} onClick={openEditor}>편집</button>
      <button type="button" className="team-text-button team-danger-text" disabled={!verified}
        aria-label={item.title + ' 준비 철회'} onClick={() => { action.setError(null); setAsking(item.version); }}>철회</button>
    </div>}
    {editor && <form className="meeting-editor" aria-label="준비 편집" onSubmit={event => {
      event.preventDefault();
      if (editor.version !== item.version) return;
      void action.run(async signal => {
        const fields = preparationWrite(editor.draft);
        if (fields.dueKind === 'FIXED' && editor.draft.due === toInputTime(item.fixedDueAt)) {
          fields.fixedDueAt = item.fixedDueAt;
        }
        try {
          const saved = await editPreparation(teamId, id, item.id, accountId, { ...fields, expectedVersion: editor.version }, signal);
          if (!signal.aborted) { onSaved(saved); closeEditor(); }
        } catch (error) {
          await recover(error, signal);
          throw error;
        }
      });
    }}>
      <fieldset className="meeting-plain meeting-fields" disabled={!verified || action.busy}>
        <PreparationFields draft={editor.draft} members={members}
          onChange={change => setEditor({ ...editor, draft: { ...editor.draft, ...change } })} />
        {editor.version !== item.version && <p role="status">다른 화면에서 준비가 변경됐어요. 최신 준비를 열어 확인해 주세요.</p>}
        <div className="team-actions">
          <button className="team-primary" disabled={editor.version !== item.version || missingAssignee(editor.draft, members)}>수정 저장</button>
          {editor.version !== item.version && <button className="team-secondary" type="button" onClick={openEditor}>최신 준비 열기</button>}
          <button className="team-text-button" type="button" onClick={closeEditor}>닫기</button>
        </div>
      </fieldset>
    </form>}
    {asking === null && <RequestError error={action.error} />}
    {asking !== null && verified && <ConfirmationDialog title="이 준비를 철회할까요?"
      description="회차에서 준비가 숨겨져요. 이미 담은 개인 할 일과 완료 기록, 메모는 계속 볼 수 있어요."
      button="준비 철회" close={() => setAsking(null)} busy={action.busy} error={action.error} confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          try {
            await revokePreparation(teamId, id, item.id, accountId, asking, signal);
            if (!signal.aborted) onRevoked(item.id);
          } catch (error) {
            await recover(error, signal);
            if (!signal.aborted && (hasErrorStatus(error, 409, 404) || isUncertainWrite(error))) setAsking(null);
            throw error;
          }
        });
      }} />}
  </>;
}
