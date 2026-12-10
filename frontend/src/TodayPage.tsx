import { AiPanel } from './AiPanel';
import { useCallback, useEffect, useRef, useState } from 'react';
import { MeetingDate } from './MeetingFields';
import { recordUsage } from './entitlementApi';
import { AttachmentPanel } from './AttachmentPanel';
import { TodayLiveStages } from './LiveMeeting';
import { PlannerEditor } from './PlannerEditor';
import { PlannerCalendar } from './PlannerCalendar';
import { FocusTimer } from './FocusTimer';
import { ReflectionPanel } from './ReflectionPanel';
import { RoutinePanel } from './RoutinePanel';
import { TaskShareDialog } from './TaskShareDialog';
import { TeamApiError, teamErrorMessage } from './shared/api/http';
import { meetingPath, navigateTo } from './teamEntry';
import { getPersonalTask, getPlannerDay, getToday, getUnplannedPage, updatePersonalTask } from './todayApi';
import type { PersonalTask, PlannerItem, PlannerKind } from './todayApi';
import { ItemReminder } from './ConnectedPlanner';
import { TodayTask } from './TodayTask';
import { useTeamAction, useTeamQuery } from './shared/api/useTeamRequests';

const dateFormat = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul', year: 'numeric', month: 'long', day: 'numeric', weekday: 'long',
});
const seoulDay = new Intl.DateTimeFormat('sv-SE', {
  timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit',
});

async function readOutsideToday(id: string, signal: AbortSignal) {
  try {
    return await getPersonalTask(id, signal);
  } catch (error) {
    if (error instanceof TeamApiError && error.status === 404) return null;
    throw error;
  }
}

async function readTodayPage(date: string | null, taskId: string | null, editingIds: Set<string>, signal: AbortSignal) {
  const today = date ? await getPlannerDay(date, signal) : await getToday(signal);
  const retained = new Set(editingIds);
  if (taskId) retained.add(taskId);
  for (const task of [...today.tasks, ...today.unplannedTasks]) retained.delete(task.id);
  const extra = await Promise.all([...retained].map(id => readOutsideToday(id, signal)));
  return { ...today, extra: extra.filter(task => task !== null), taskId, selectedDate: date };
}

function plannedOn(task: PersonalTask, date: string) {
  return task.plannedDate === date || (!!task.dueAt && seoulDay.format(new Date(task.dueAt)) === date);
}

function shiftDate(date: string, days: number) {
  const value = new Date(date + 'T12:00:00Z');
  value.setUTCDate(value.getUTCDate() + days);
  return value.toISOString().slice(0, 10);
}

function ManualTask({ task, accountId, checkSession, onUpdate, edit, share, reload }: {
  task: PersonalTask; accountId: string; checkSession: () => void; onUpdate: (task: PersonalTask) => void;
  edit: () => void; share: () => void; reload: () => void;
}) {
  const action = useTeamAction(checkSession);
  const id = 'task-' + task.id;
  return <article className="today-task" id={id} aria-labelledby={id + '-title'} tabIndex={-1}>
    <div className="today-task-heading">
      <h3 id={id + '-title'}>{task.title}</h3>
      <label className="today-check"><input type="checkbox" checked={!!task.completedAt} disabled={action.busy}
        onChange={event => {
          const isCompleted = event.target.checked;
          void action.run(async signal => {
            try {
              const saved = await updatePersonalTask(task.id, accountId, { isCompleted, expectedVersion: task.version }, signal);
              if (!signal.aborted) onUpdate(saved);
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
        }} />완료</label>
    </div>
    <div className="today-source">
      <span>{task.plannedDate ? <>할 날짜 <time dateTime={task.plannedDate}>{task.plannedDate}</time> · 시간 미정</> : '할 날짜 미정'}</span>
      <span>{task.dueAt ? <>기한 <MeetingDate value={task.dueAt} /></> : '기한 미정'}</span>
    </div>
    {task.memo && <p className="planner-memo">{task.memo}</p>}
    <div className="team-actions">
      <button className="team-text-button" type="button" aria-label={task.title + ' 편집'} onClick={edit}>편집</button>
      <button className="team-text-button" type="button" aria-label={task.title + ' 공유'} onClick={share}>회차에 공유</button>
    </div>
    {action.error != null && <p className="team-error" role="alert">{teamErrorMessage(action.error)}</p>}
  </article>;
}

export function TodayPage({ accountId, accountToday, active, checkSession, taskId, date }: {
  accountId: string; accountToday: string; active: boolean; checkSession: () => void; taskId: string | null; date: string | null;
}) {
  const editingIds = useRef(new Set<string>());
  const [calendarOpen, setCalendarOpen] = useState(false);
  const calendarFocus = useRef<{ date: string; headingId: string } | null>(null);
  const read = useCallback((signal: AbortSignal) => readTodayPage(date, taskId, editingIds.current, signal), [date, taskId]);
  const [aiRevision,setAiRevision]=useState(0);
  const query = useTeamQuery(read, active, checkSession, true, aiRevision);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const visible = active && !query.loading && data?.taskId === taskId && data.selectedDate === date && !error;
  const countedVisit = useRef(false);
  useEffect(() => {
    if (!visible || taskId || date || countedVisit.current) return;
    countedVisit.current = true;
    const key = 'shareroom.today-visited.' + accountId;
    try {
      if (localStorage.getItem(key)) recordUsage(accountId, 'TODAY_OPENED', null, null);
      else localStorage.setItem(key, '1');
    } catch {
      // Visits still work when this browser blocks local storage.
    }
  }, [accountId, date, taskId, visible]);
  const [editor, setEditor] = useState<{ kind: PlannerKind; item: PlannerItem | null } | null>(null);
  const [notice, setNotice] = useState('');
  const [sharingTaskId, setSharingTaskId] = useState<string | null>(null);
  const [reflectionRevision, setReflectionRevision] = useState(0);
  const heading = useRef<HTMLHeadingElement>(null);
  const focused = useRef<string | null>(null);
  const restoreFocus = useRef(false);
  useEffect(() => {
    if (!visible) return;
    if (taskId && focused.current !== taskId) {
      (document.getElementById('task-' + taskId) ?? heading.current)?.focus();
    } else if (restoreFocus.current) {
      heading.current?.focus();
    }
    focused.current = taskId;
    restoreFocus.current = false;
  }, [taskId, visible]);

  const trackEditing = useCallback((id: string, editing: boolean) => {
    if (editing) editingIds.current.add(id);
    else editingIds.current.delete(id);
  }, []);

  const more = useTeamAction(checkSession);
  function loadMore() {
    const cursor = data?.unplannedNextCursor;
    if (!cursor || !data) return;
    void more.run(async signal => {
      const page = await getUnplannedPage(cursor, signal);
      if (signal.aborted) return;
      query.update(previous => {
        if (previous.selectedDate !== data.selectedDate || previous.unplannedNextCursor !== cursor) return previous;
        const tasks = new Map(previous.unplannedTasks.map(task => [task.id, task]));
        for (const task of page.items) {
          if ((tasks.get(task.id)?.version ?? -1) <= task.version) tasks.set(task.id, task);
        }
        return { ...previous, unplannedTasks: [...tasks.values()], unplannedNextCursor: page.nextCursor,
          extra: previous.extra.filter(task => !tasks.has(task.id)) };
      });
    });
  }

  function refreshReflection() {
    setReflectionRevision(current => current + 1);
  }

  function replaceTask(updated: PersonalTask) {
    const prior = data?.unplannedTasks.find(task => task.id === updated.id);
    query.update(previous => {
      const belongsToday = plannedOn(updated, previous.date) || (!previous.selectedDate && !!updated.capturedDate
        && (!updated.completedAt || seoulDay.format(new Date(updated.completedAt)) === previous.date));
      const unplanned = !updated.capturedDate && !updated.plannedDate && !updated.dueAt;
      function replace(items: PersonalTask[], include: boolean) {
        if (!include) return items.filter(task => task.id !== updated.id);
        return items.some(task => task.id === updated.id)
          ? items.map(task => task.id === updated.id ? updated : task)
          : [...items, updated];
      }
      const tasks = replace(previous.tasks, belongsToday);
      const counted = tasks.filter(task => plannedOn(task, previous.date));
      return { ...previous, tasks, extra: replace(previous.extra, !belongsToday && !unplanned),
        unplannedTasks: replace(previous.unplannedTasks, unplanned),
        progress: { total: counted.length, done: counted.filter(task => !!task.completedAt).length } };
    });
    if (prior && !!prior.completedAt !== !!updated.completedAt) query.reload();
    refreshReflection();
  }

  function chooseDay(next: string | null) {
    setNotice('');
    navigateTo(next ? '/today#date-' + next : '/today');
  }

  function navigateCalendar(next: string, headingId: string) {
    if (visible && data?.date === next) {
      document.getElementById(headingId)?.focus();
      return;
    }
    calendarFocus.current = { date: next, headingId };
    chooseDay(next);
  }

  useEffect(() => {
    const target = calendarFocus.current;
    if (visible && target && data?.date === target.date) {
      document.getElementById(target.headingId)?.focus();
      calendarFocus.current = null;
    }
  }, [visible, data?.date]);

  function manualRow(task: PersonalTask) {
    return <div className="today-item" key={task.id}>
      <ManualTask task={task} accountId={accountId} checkSession={checkSession} onUpdate={replaceTask}
        edit={() => setEditor({ kind: 'task', item: task })} share={() => setSharingTaskId(task.id)} reload={query.reload} />
      {task.dueAt && !task.completedAt && <ItemReminder kind="TASK" id={task.id}/>}
    </div>;
  }

  const schedule = data ? [
    ...data.meetings.map(meeting => ({ type: 'meeting' as const, item: meeting })),
    ...data.events.map(event => ({ type: 'event' as const, item: event })),
  ].sort((first, second) => Date.parse(first.item.startsAt) - Date.parse(second.item.startsAt)) : [];
  const manualTasks = data?.tasks.filter(task => !task.capturedDate) ?? [];
  const capturedTasks = data?.tasks.filter(task => !!task.capturedDate) ?? [];

  return <>
    <div className="team-page-heading">
      <div>
        <h1 ref={heading} tabIndex={-1}>오늘</h1>
        {visible && data && <time className="today-date" dateTime={data.date}>
          {dateFormat.format(new Date(data.date + 'T00:00:00+09:00'))} · 서울 기준
        </time>}
      </div>
    </div>
    {active && <FocusTimer accountId={accountId} />}
    <TodayLiveStages active={active} checkSession={checkSession} />
    {data && <div className="planner-date-nav" aria-label="날짜 이동">
      <button className="team-secondary" type="button" aria-label="이전 날짜" disabled={!visible || data.date === '0001-01-01'}
        onClick={() => chooseDay(shiftDate(data.date, -1))}>‹</button>
      <label>볼 날짜<input type="date" min="0001-01-01" max="9999-12-31" value={data.date} disabled={!visible}
        onChange={event => { if (event.target.value && event.target.validity.valid) chooseDay(event.target.value); }} /></label>
      <button className="team-secondary" type="button" aria-label="다음 날짜" disabled={!visible || data.date === '9999-12-31'}
        onClick={() => chooseDay(shiftDate(data.date, 1))}>›</button>
      <button className="team-secondary" type="button" disabled={!date} onClick={() => chooseDay(null)}>오늘로</button>
      <button className="team-secondary" type="button" aria-expanded={calendarOpen}
        onClick={() => setCalendarOpen(open => !open)}>월간 캘린더</button>
    </div>}
    {calendarOpen && visible && data && <PlannerCalendar key={accountId + data.date.slice(0, 7)}
      selected={data.date} today={accountToday} revision={aiRevision}
      chooseDay={next => navigateCalendar(next, 'planner-schedule-heading')}
      browseMonth={next => navigateCalendar(next, 'planner-calendar-month')} checkSession={checkSession}/>}
    {(query.loading || (!error && !visible)) && <p role="status">오늘 목록을 불러오고 있어요.</p>}
    {!!error && !query.checking && <section className="team-card">
      <p role="alert">오늘 목록을 불러오지 못했어요. {teamErrorMessage(error)}</p>
      <button className="team-secondary" type="button" onClick={() => {
        restoreFocus.current = true;
        query.reload();
      }}>오늘 다시 불러오기</button>
      {date && <button className="team-secondary" type="button" onClick={() => chooseDay(null)}>오늘 보기</button>}
    </section>}
    {notice && <p className="team-message" role="status">{notice}</p>}
    {data && <div hidden={!visible}>
      {taskId && ![...data.tasks, ...data.extra, ...data.unplannedTasks].some(task => task.id === taskId) &&
        <p role="alert" className="team-message">이 준비를 열 수 없어요.</p>}
      <div className="today-columns">
        <section className="team-card today-schedule" aria-label={date ? '선택한 날짜 일정' : '오늘 일정'}>
          <div className="today-task-heading">
            <h2 id="planner-schedule-heading" tabIndex={-1}>{date ? '일정' : '오늘 일정'}</h2>
            <button className="team-secondary" type="button" onClick={() => setEditor({ kind: 'event', item: null })}>개인 약속 추가</button>
          </div>
          {schedule.length ? <ul>
            {schedule.map(entry => <li key={entry.type + entry.item.id}>
              <span className="team-role">{entry.type === 'meeting' ? '팀 회차' : '개인 약속'}</span>
              {entry.type === 'meeting' ? <a className="team-text-link" href={meetingPath(entry.item.teamId, entry.item.id)}>{entry.item.title}</a>
                : <button className="team-text-button planner-event-title" type="button" aria-label={entry.item.title + ' 편집'} autoFocus={location.hash.endsWith('-event-' + entry.item.id)}
                  onClick={() => setEditor({ kind: 'event', item: entry.item })}>{entry.item.title}</button>}
              <MeetingDate value={entry.item.startsAt} />
              {entry.type === 'event' && <ItemReminder kind="PERSONAL_EVENT" id={entry.item.id}/>}
              {entry.type === 'event' && entry.item.endsAt && <span className="team-meta">종료 <MeetingDate value={entry.item.endsAt} /></span>}
              {entry.type === 'event' && entry.item.memo && <p className="planner-memo">{entry.item.memo}</p>}
            </li>)}
          </ul> : <p>{date ? '예정된 일정이 없어요.' : '오늘 예정된 일정이 없어요.'}</p>}
        </section>
        <div className="team-card today-tasks">
          <section aria-label="할 일">
            <div className="today-task-heading">
              <h2>할 일</h2>
              <button className="team-secondary" type="button" onClick={() => setEditor({ kind: 'task', item: null })}>할 일 추가</button>
            </div>
            <p className="team-meta">날짜별 진행률 {data.progress.done} / {data.progress.total} 완료</p>
            {manualTasks.length ? manualTasks.map(manualRow) : <p>이 날짜에 계획했거나 기한이 있는 개인 할 일이 없어요.</p>}
            {(data.unplannedTasks.length > 0 || data.unplannedNextCursor) && <section aria-label="날짜 미정 할 일" className="planner-subsection">
              <h2>날짜 미정 할 일</h2>
              {data.unplannedTasks.map(manualRow)}
              {data.unplannedNextCursor && <button type="button" className="team-secondary"
                disabled={!active || more.busy || query.checking} onClick={loadMore}>날짜 미정 할 일 더 보기</button>}
              {more.error != null && <p role="alert">{teamErrorMessage(more.error)}</p>}
            </section>}
          </section>
          <section aria-label="내 준비" className="planner-subsection">
            <h2>내 준비</h2>
            {!capturedTasks.length && <p>{date ? '이 날짜에 담긴 준비가 없어요.' : '오늘 목록에 담긴 준비가 없어요.'}</p>}
            {[...capturedTasks, ...data.extra.filter(task => task.capturedDate)].map((task, index) => <div className="today-item" key={task.id}>
              {index === capturedTasks.length && <h2 className="today-selected">지난 완료</h2>}
              <TodayTask task={task} accountId={accountId} checkSession={checkSession}
                onUpdate={replaceTask} trackEditing={trackEditing} reload={query.reload} share={() => setSharingTaskId(task.id)} />
              {task.dueAt && !task.completedAt && <ItemReminder kind="TASK" id={task.id}/>}
            </div>)}
          </section>
          {data.extra.filter(task => !task.capturedDate).map(manualRow)}
        </div>
      </div>
      <div className="planner-day-sections" key={data.date}>
        <RoutinePanel date={data.date} editable={!date || data.date === accountToday} accountId={accountId} checkSession={checkSession}
          onChange={refreshReflection} dataRevision={aiRevision} />
        <ReflectionPanel date={data.date} editable={(!date || data.date <= accountToday) && data.date !== '9999-12-31'}
          accountId={accountId} checkSession={checkSession} reloadToday={query.reload} dataRevision={reflectionRevision} />
      </div>
      {visible && <AiPanel key={accountId} accountId={accountId} date={data.date} dataRevision={reflectionRevision} targets={[
        ...[...data.tasks,...data.unplannedTasks].filter((t,i,a)=>!t.source && a.findIndex(x=>x.id===t.id)===i).map(t=>({...t,resource:'TASK' as const})),
        ...data.events.map(e=>({...e,resource:'EVENT' as const}))]} onApplied={()=>{setAiRevision(v=>v+1);refreshReflection();}}/>}
      <AttachmentPanel context={{ kind: 'personal' }} accountId={accountId} verified={visible && !query.checking}
        checkSession={checkSession} />
    </div>}
    {editor && active && data && <PlannerEditor kind={editor.kind} item={editor.item} date={data.date} accountId={accountId}
      checkSession={checkSession} close={() => setEditor(null)} onSaved={message => {
        if (editor.kind === 'task') refreshReflection();
        setEditor(null);
        setNotice(message);
        restoreFocus.current = true;
        query.reload();
      }} />}
    {sharingTaskId && active && <TaskShareDialog taskId={sharingTaskId} accountId={accountId} checkSession={checkSession}
      onClose={() => setSharingTaskId(null)} />}
  </>;
}
