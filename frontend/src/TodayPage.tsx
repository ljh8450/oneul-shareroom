import { useCallback, useEffect, useRef } from 'react';
import { MeetingDate } from './MeetingFields';
import { TeamApiError, teamErrorMessage } from './teamApi';
import { meetingPath } from './teamEntry';
import { getPersonalTask, getToday } from './todayApi';
import type { PersonalTask } from './todayApi';
import { TodayTask } from './TodayTask';
import { useTeamQuery } from './useTeamRequests';
import './today.css';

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

async function readTodayPage(taskId: string | null, editingIds: Set<string>, signal: AbortSignal) {
  const today = await getToday(signal);
  const retained = new Set(editingIds);
  if (taskId) retained.add(taskId);
  for (const task of today.tasks) retained.delete(task.id);
  const extra = await Promise.all([...retained].map(id => readOutsideToday(id, signal)));
  return { ...today, extra: extra.filter(task => task !== null), taskId };
}

export function TodayPage({ accountId, active, checkSession, taskId }: {
  accountId: string; active: boolean; checkSession: () => void; taskId: string | null;
}) {
  const editingIds = useRef(new Set<string>());
  const writeRevision = useRef(0);
  const read = useCallback(async (signal: AbortSignal) => {
    // A tab refresh can start before an in-flight save returns. Read its committed version.
    let revision;
    let page;
    do {
      revision = writeRevision.current;
      page = await readTodayPage(taskId, editingIds.current, signal);
    } while (!signal.aborted && revision !== writeRevision.current);
    return page;
  }, [taskId]);
  const query = useTeamQuery(read, active, checkSession, true);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const verified = active && !query.checking && data?.taskId === taskId && !error;
  const heading = useRef<HTMLHeadingElement>(null);
  const focused = useRef<string | null>(null);
  const restoreFocus = useRef(false);
  useEffect(() => {
    if (!verified) return;
    if (taskId && focused.current !== taskId) {
      (document.getElementById('task-' + taskId) ?? heading.current)?.focus();
    } else if (restoreFocus.current) {
      heading.current?.focus();
    }
    focused.current = taskId;
    restoreFocus.current = false;
  }, [taskId, verified]);

  const trackEditing = useCallback((id: string, editing: boolean) => {
    if (editing) editingIds.current.add(id);
    else editingIds.current.delete(id);
  }, []);

  function replaceTask(updated: PersonalTask) {
    writeRevision.current++;
    query.update(previous => {
      const belongsToday = !updated.completedAt || seoulDay.format(new Date(updated.completedAt)) === previous.date;
      function replace(items: PersonalTask[], include: boolean) {
        if (!include) return items.filter(task => task.id !== updated.id);
        return items.some(task => task.id === updated.id)
          ? items.map(task => task.id === updated.id ? updated : task)
          : [...items, updated];
      }
      return { ...previous, tasks: replace(previous.tasks, belongsToday), extra: replace(previous.extra, !belongsToday) };
    });
  }
  return <>
    <div className="team-page-heading">
      <div>
        <h1 ref={heading} tabIndex={-1}>오늘</h1>
        {verified && data && <time className="today-date" dateTime={data.date}>
          {dateFormat.format(new Date(data.date + 'T00:00:00+09:00'))} · 서울 기준
        </time>}
      </div>
    </div>
    {(query.checking || (!error && !verified)) && <p role="status">오늘 목록을 불러오고 있어요.</p>}
    {!!error && !query.checking && <section className="team-card">
      <p role="alert">오늘 목록을 불러오지 못했어요. {teamErrorMessage(error)}</p>
      <button className="team-secondary" type="button" onClick={() => {
        restoreFocus.current = true;
        query.reload();
      }}>오늘 다시 불러오기</button>
    </section>}
    {data && <div hidden={!verified}>
      {taskId && ![...data.tasks, ...data.extra].some(task => task.id === taskId) &&
        <p role="alert" className="team-message">이 준비를 열 수 없어요.</p>}
      <div className="today-columns">
        <section className="team-card today-schedule" aria-label="오늘 일정">
          <h2>오늘 일정</h2>
          {data.meetings.length ? <ul>
            {data.meetings.map(meeting => <li key={meeting.id}>
              <a className="team-text-link" href={meetingPath(meeting.teamId, meeting.id)}>{meeting.title}</a>
              <MeetingDate value={meeting.startsAt} />
            </li>)}
          </ul> : <p>오늘 예정된 회차가 없어요.</p>}
        </section>
        <section className="team-card today-tasks" aria-label="내 준비">
          <h2>내 준비</h2>
          {!data.tasks.length && <p>오늘 목록에 담긴 준비가 없어요.</p>}
          {[...data.tasks, ...data.extra].map((task, index) => <div className="today-item" key={task.id}>
            {index === data.tasks.length && <h2 className="today-selected">지난 완료</h2>}
            <TodayTask task={task} accountId={accountId} checkSession={checkSession}
              onUpdate={replaceTask} trackEditing={trackEditing} reload={query.reload} />
          </div>)}
        </section>
      </div>
    </div>}
  </>;
}
