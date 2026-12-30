import { useEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { DayTime } from '../../shared/ui/SeoulDate';
import { getPersonalTask, updatePersonalTask, type PersonalTask } from './todayApi';
import { ItemReminder } from './ConnectedPlanner';

export function ManualTask({ task, day, accountId, checkSession, onUpdate, edit, share, reload, undo, compact }: {
  compact: boolean;
  task: PersonalTask; day: string; accountId: string; checkSession: () => void;
  onUpdate: (task: PersonalTask, changed?: boolean) => void;
  edit: () => void; share: () => void; reload: () => void; undo: boolean;
}) {
  const action = useTeamAction(checkSession);
  const id = 'task-' + task.id;
  const checkbox = useRef<HTMLInputElement>(null);
  const undoButton = useRef<HTMLButtonElement>(null);
  const restoreFocus = useRef(false);
  const [expanded, setExpanded] = useState(false);

  useEffect(() => {
    if (action.busy || !restoreFocus.current) return;
    restoreFocus.current = false;
    if (document.activeElement === document.body) {
      (undo ? undoButton : checkbox).current?.focus({ preventScroll: true });
    }
  }, [action.busy, undo]);

  function setCompleted(isCompleted: boolean) {
    restoreFocus.current = true;
    void action.run(async signal => {
      try {
        const saved = await updatePersonalTask(task.id, accountId, { isCompleted, expectedVersion: task.version }, signal);
        if (!signal.aborted) onUpdate(saved, true);
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError && error.code === 'VERSION_CONFLICT') {
          try {
            const latest = await getPersonalTask(task.id, signal);
            if (!signal.aborted) onUpdate(latest);
          } catch (readError) {
            if (!signal.aborted && readError instanceof TeamApiError && readError.status === 404) reload();
            throw readError;
          }
          throw new TeamApiError(409, 'PLANNER_VERSION_CONFLICT');
        }
        if (!signal.aborted && error instanceof TeamApiError && error.status === 404) reload();
        throw error;
      }
    });
  }

  if (undo) return <div className="task-undo">
    <div role="status"><strong>{task.title}</strong>
      {task.completedAt ? '완료로 표시했어요.' : '완료를 해제했어요.'}
    </div>
    <button ref={undoButton} type="button" className="team-secondary" disabled={action.busy}
      onClick={() => setCompleted(!task.completedAt)}>되돌리기</button>
    {action.error != null && <p className="team-error" role="alert">{teamErrorMessage(action.error)}</p>}
  </div>;

  return <article className="today-task" id={id} aria-labelledby={id + '-title'} tabIndex={-1}>
    <div className="today-task-heading">
      <h3 id={id + '-title'}>{compact ? <button className="task-disclosure" type="button" aria-expanded={expanded}
        onClick={() => setExpanded(!expanded)}><span>{task.title}</span><MobileIcon name="right" /></button> : task.title}</h3>
      <label className="today-check"><input ref={checkbox} type="checkbox" checked={!!task.completedAt} disabled={action.busy}
        aria-describedby={id + '-title'} onChange={event => setCompleted(event.target.checked)} /><span>완료</span></label>
    </div>
    {(task.plannedDate !== day || task.dueAt) && <div className="today-source">
      {task.plannedDate !== day && <span>{task.plannedDate
        ? <>할 날짜 <time dateTime={task.plannedDate}>{task.plannedDate}</time></> : '할 날짜 미정'}</span>}
      {task.dueAt && <span>기한 <DayTime value={task.dueAt} date={day} /></span>}
    </div>}
    <div hidden={compact && !expanded}>
      {task.memo && <p className="planner-memo">{task.memo}</p>}
      <div className="team-actions">
        <button className="team-text-button" type="button" aria-label={task.title + ' 편집'} onClick={edit}>편집</button>
        <button className="team-text-button" type="button" aria-label={task.title + ' 공유'} onClick={share}>회차에 공유</button>
        {task.dueAt && !task.completedAt && <ItemReminder key={task.version} kind="TASK" id={task.id}/>}
      </div>
    </div>
    {action.error != null && <p className="team-error" role="alert">{teamErrorMessage(action.error)}</p>}
  </article>;
}
