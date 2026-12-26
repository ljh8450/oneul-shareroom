import { type ReactNode, useEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { toInputTime } from '../../shared/ui/SeoulDate';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { meetingPath } from '../../teamEntry';
import { getPersonalTask, updatePersonalTask } from './todayApi';
import type { PersonalTask, TaskChanges } from './todayApi';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { ItemReminder } from './ConnectedPlanner';
import { TaskFiles } from '../meeting/AttachmentPanel';

type Conflict = { changes: TaskChanges; loaded: boolean };

function PreparationDue({ value, day }: { value: string; day: string }) {
  const local = toInputTime(value);
  const sameYear = local.slice(0, 4) === day.slice(0, 4);
  const date = local.startsWith(day) ? '' : local.slice(sameYear ? 5 : 0, 10).replaceAll('-', '.') + ' ';
  return <time dateTime={value} aria-label={local.replace('T', ' ') + ' 서울'}>{date}{local.slice(11)}</time>;
}

export function TodayTask({ task, day, teamLabel, accountId, checkSession, onUpdate, trackEditing, reload, share, nextPreparation }: {
  task: PersonalTask; day: string; teamLabel?: string; accountId: string; checkSession: () => void;
  onUpdate: (task: PersonalTask) => void; trackEditing: (id: string, editing: boolean) => void; reload: () => void; share: () => void;
  nextPreparation: ReactNode;
}) {
  const [expanded, setExpanded] = useState(false);
  const toggle = useRef<HTMLButtonElement>(null);
  const [draft, setDraft] = useState<{ text: string; version: number } | null>(null);
  const [conflict, setConflict] = useState<Conflict | null>(null);
  const [notice, setNotice] = useState('');
  const action = useTeamAction(checkSession);
  const memoInput = useRef<HTMLTextAreaElement>(null);
  const checkbox = useRef<HTMLInputElement>(null);
  const recover = useRef<HTMLButtonElement>(null);
  const focusAfter = useRef<'memo' | 'completion' | null>(null);
  const memo = draft?.text ?? task.memo ?? '';
  const memoLength = [...memo].length;
  const editing = draft !== null || conflict !== null || action.busy;

  useEffect(() => {
    trackEditing(task.id, editing);
    return () => trackEditing(task.id, false);
  }, [task.id, editing, trackEditing]);

  useEffect(() => {
    if (!action.busy && focusAfter.current) {
      if (conflict && focusAfter.current === 'completion') recover.current?.focus();
      else if (focusAfter.current === 'memo') (expanded ? memoInput : toggle).current?.focus();
      else checkbox.current?.focus();
      focusAfter.current = null;
    }
  }, [action.busy, conflict, expanded]);

  function focusField(changes: TaskChanges) {
    focusAfter.current = 'memo' in changes ? 'memo' : 'completion';
  }

  async function refreshConflict(changes: TaskChanges, signal: AbortSignal) {
    setConflict({ changes, loaded: false });
    try {
      const latest = await getPersonalTask(task.id, signal);
      if (signal.aborted) return;
      onUpdate(latest);
      setConflict({ changes, loaded: true });
    } catch (error) {
      if (!signal.aborted && error instanceof TeamApiError && error.status === 404) reload();
      throw error;
    }
  }

  function save(changes: TaskChanges, version: number) {
    void action.run(async signal => {
      setNotice('');
      focusField(changes);
      try {
        const updated = await updatePersonalTask(task.id, accountId, { ...changes, expectedVersion: version }, signal);
        if (signal.aborted) return;
        onUpdate(updated);
        if ('memo' in changes) {
          setDraft(null);
          setNotice(updated.memo == null ? '메모를 지웠어요.' : '메모를 저장했어요.');
        } else {
          setDraft(prior => prior?.version === version ? { ...prior, version: updated.version } : prior);
          setNotice(updated.completedAt ? '완료로 표시했어요.' : '완료를 해제했어요.');
        }
        setConflict(null);
      } catch (error) {
        if (signal.aborted) return;
        if (error instanceof TeamApiError && error.status === 409) {
          await refreshConflict(changes, signal);
        } else {
          if (error instanceof TeamApiError && error.status === 404) reload();
          throw error;
        }
      }
    });
  }

  const id = 'task-' + task.id;
  return <article className="today-task" id={id} aria-labelledby={id + '-title'} tabIndex={-1}>
    <div className="preparation-summary">
      <label className="today-check">
        <input ref={checkbox} type="checkbox" aria-label="완료" aria-describedby={id + '-title ' + id + '-meta'}
          checked={!!task.completedAt} disabled={action.busy || !!conflict}
          onChange={event => save({ isCompleted: event.target.checked }, task.version)} />
      </label>
      <h3>
        <button type="button" className="preparation-toggle" ref={toggle} aria-expanded={expanded}
          aria-controls={id + '-details'} aria-labelledby={id + '-title'} aria-describedby={id + '-meta'}
          onClick={() => { setExpanded(open => !open); setNotice(''); }}>
          <span className="preparation-title" id={id + '-title'}>{task.title}</span>
          <span className="preparation-meta" id={id + '-meta'}>
            {task.source && teamLabel && <span id={id + '-team'}>{teamLabel}</span>}
            {task.source && <span>기한 {task.dueAt ? <PreparationDue value={task.dueAt} day={day} /> : '미정'}</span>}
            {(draft || memo) && <span className="preparation-memo-state">{draft ? '메모 작성 중' : '메모 있음'}</span>}
          </span>
          <MobileIcon name="right" />
        </button>
      </h3>
    </div>
    <div id={id + '-details'} hidden={!expanded} className="preparation-details">
      <form className="today-memo" onSubmit={event => {
        event.preventDefault();
        if (draft && !conflict && memoLength <= 1000) save({ memo: memo || null }, draft.version);
      }}>
        <label htmlFor={id + '-memo'}>개인 메모</label>
        <textarea ref={memoInput} id={id + '-memo'} rows={2} value={memo} readOnly={action.busy}
          aria-invalid={memoLength > 1000 || undefined}
          aria-describedby={memoLength > 1000 ? id + '-limit' : undefined}
          onChange={event => {
            const text = event.target.value;
            setDraft(previous => ({ text, version: previous?.version ?? task.version }));
            setNotice('');
          }} />
        {memoLength > 1000 && <p className="team-error" id={id + '-limit'} role="alert">메모는 1,000자까지 저장할 수 있어요. 현재 {memoLength}자예요.</p>}
        {draft && !conflict && <button className="team-secondary" type="submit"
          disabled={memoLength > 1000 || action.busy}>메모 저장</button>}
      </form>
      {task.source && <TaskFiles key={task.source.preparationId + task.source.meetingStatus}
        title={task.title} teamId={task.source.teamId}
        target={{ meetingId: task.source.meetingId, preparationId: task.source.preparationId }}
        accountId={accountId} verified={!action.busy} checkSession={checkSession} />}
      <div className="team-actions">
        {task.source && <a className="team-text-link" aria-describedby={teamLabel ? id + '-team' : undefined}
          href={meetingPath(task.source.teamId, task.source.meetingId)}>출처 회차 열기</a>}
        <button className="team-text-button" type="button" aria-label={task.title + ' 공유'} onClick={share}>회차에 공유</button>
        {task.dueAt && !task.completedAt && <ItemReminder key={task.dueAt} kind="TASK" id={task.id} />}
      </div>
      {nextPreparation && <div className="preparation-links">{nextPreparation}</div>}
    </div>
    {conflict && <div className="today-conflict">
      <p role="alert">다른 기기에서 이 준비를 수정했어요.</p>
      {conflict.loaded ? <>
        <p>저장된 메모 <strong>{task.memo || '없음'}</strong></p>
        <p>저장된 상태 <strong>{task.completedAt ? '완료' : '미완료'}</strong>
          {'isCompleted' in conflict.changes && <> · 내 변경 <strong>{conflict.changes.isCompleted ? '완료' : '미완료'}</strong></>}</p>
        <div className="team-actions">
          <button ref={recover} className="team-primary" type="button" disabled={action.busy || ('memo' in conflict.changes && memoLength > 1000)}
            onClick={() => save('memo' in conflict.changes ? { memo: memo || null } : conflict.changes, task.version)}>
            내 변경 다시 적용
          </button>
          <button className="team-secondary" type="button" disabled={action.busy} onClick={() => {
            if ('memo' in conflict.changes) setDraft(null);
            setConflict(null);
            action.setError(null);
            setNotice('최신 값을 유지했어요.');
            if ('memo' in conflict.changes) (expanded ? memoInput : toggle).current?.focus();
            else requestAnimationFrame(() => checkbox.current?.focus());
          }}>최신 값 사용</button>
        </div>
      </> : <button ref={recover} className="team-secondary" type="button" disabled={action.busy}
        onClick={() => {
          focusField(conflict.changes);
          void action.run(signal => refreshConflict(conflict.changes, signal));
        }}>최신 값 다시 불러오기</button>}
    </div>}
    {action.error != null && <p className="team-message team-error" role="alert">{teamErrorMessage(action.error)}</p>}
    <p className="team-meta preparation-status" role="status">{notice}</p>
  </article>;
}
