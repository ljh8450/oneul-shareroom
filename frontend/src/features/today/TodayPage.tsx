import { useMobileViews } from '../../shared/ui/useMobileViews';
import { MobileIcon } from '../../MobileIcon';
import { AiPanel } from '../ai/AiPanel';
import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import { ChoiceBar } from '../../shared/ui/ChoiceBar';
import { DayTime } from '../../shared/ui/SeoulDate';
import { recordUsage } from '../entitlement/entitlementApi';
import { AttachmentPanel } from '../meeting/AttachmentPanel';
import { useFileEntry } from '../meeting/useFileEntry';
import { TodayLiveStages } from '../meeting/live/LiveMeeting';
import { PlannerEditor } from './PlannerEditor';
import { PlannerCalendar } from './PlannerCalendar';
import { dashboard } from '../../screens';
import type { Period } from './PlannerDashboard';
import { FocusTimer } from './FocusTimer';
import { WeeklyStats } from './WeeklyStats';
import { ReflectionPanel, type ReflectionDraft } from './ReflectionPanel';
import { RoutinePanel, type RoutinePreview } from './RoutinePanel';
import { RemainingDay } from './RemainingDay';
import type { TakeToday } from './entry';
import { TaskShareDialog } from './TaskShareDialog';
import { teamErrorMessage } from '../../shared/api/http';
import { meetingPath, navigateTo } from '../../teamEntry';
import { ManualTask } from './ManualTask';
import type { PersonalTask, PlannerItem, PlannerKind } from './todayApi';
import { ItemReminder } from './ConnectedPlanner';
import { useTodayPage } from './useTodayPage';
import { TodayTask } from './TodayTask';
import { MeetingPreview, preparationLabel, preparationTarget } from './MeetingPreview';
import { WeekStrip } from './WeekStrip';
import './overview.css';

const mobile = matchMedia('(max-width: 640px)');
function subscribeLayout(changed: () => void) {
  mobile.addEventListener('change', changed);
  return () => mobile.removeEventListener('change', changed);
}

const weekday = new Intl.DateTimeFormat('ko-KR', { weekday: 'short', timeZone: 'Asia/Seoul' });
const dateFormat = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul', year: 'numeric', month: 'long', day: 'numeric', weekday: 'long',
});
const seoulDay = new Intl.DateTimeFormat('sv-SE', {
  timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit',
});

function plannedOn(task: PersonalTask, date: string) {
  return task.plannedDate === date || (!!task.dueAt && seoulDay.format(new Date(task.dueAt)) === date);
}

function shiftDate(date: string, days: number) {
  const value = new Date(date + 'T12:00:00Z');
  value.setUTCDate(value.getUTCDate() + days);
  return value.toISOString().slice(0, 10);
}

type TaskFilter = {
  date: string | null; taskId: string | null; value: string;
  undo?: { id: string; version: number };
};

type SavedNotice = {
  message: string;
  event?: { date: string; id: string };
  task?: { date: string | null; id: string };
};

function focusRow(id: string) {
  const target = document.getElementById(id);
  target?.focus({ preventScroll: true });
  target?.scrollIntoView({ block: 'center' });
}

export function TodayPage({ accountId, accountToday, active, checkSession, taskId, date, takeToday, planner = false }: {
  planner?: boolean;
  takeToday: TakeToday;
  accountId: string; accountToday: string; active: boolean; checkSession: () => void; taskId: string | null; date: string | null;
}) {
  const [calendarOpen, setCalendarOpen] = useState(false);
  const [period, setPeriod] = useState<Period>('week');
  const [drafts] = useState(() => new Map<string, ReflectionDraft>());
  const [datesExpanded, setDatesExpanded] = useState(false);
  const fileEntry = useFileEntry(accountId);
  const singlePanel = useSyncExternalStore(subscribeLayout, () => mobile.matches);
  const summary = useRef<import('./PlannerDashboard').SummaryCache | null>(null);
  useEffect(() => {
    const clear = () => { summary.current = null; };
    document.addEventListener('visibilitychange', clear);
    return () => document.removeEventListener('visibilitychange', clear);
  }, [accountId]);
  const calendarFocus = useRef<{ date: string; headingId: string } | null>(null);
  const [aiRevision, setAiRevision] = useState(0);
  const [taskRevision, setTaskRevision] = useState(0);
  const [taskStatsRevision, setTaskStatsRevision] = useState(0);
  const { query, data, error, visible, trackEditing, more, loadMore, createdUnplanned } = useTodayPage(
    date, taskId, active, checkSession, aiRevision + taskRevision, accountId, takeToday);
  const countedVisit = useRef(false);
  useEffect(() => {
    if (planner || !visible || taskId || date || countedVisit.current) return;
    countedVisit.current = true;
    const key = 'shareroom.today-visited.' + accountId;
    try {
      if (localStorage.getItem(key)) recordUsage(accountId, 'TODAY_OPENED', null, null);
      else localStorage.setItem(key, '1');
    } catch {
      // Visits still work when this browser blocks local storage.
    }
  }, [accountId, date, taskId, visible, planner]);
  const [editor, setEditor] = useState<{ kind: PlannerKind; item: PlannerItem | null } | null>(null);
  const [notice, setNotice] = useState<SavedNotice | null>(null);
  const eventId = date && location.hash.startsWith('#date-' + date + '-event-')
    ? location.hash.slice(('#date-' + date + '-event-').length) : null;
  const [sharingTaskId, setSharingTaskId] = useState<string | null>(null);
  const [reflectionRevision, setReflectionRevision] = useState(0);
  useEffect(() => { if (taskId || eventId || location.hash.includes('-routine-')) setCalendarOpen(false); }, [taskId, eventId, date]);
  const linkedTask = taskId && data && [...data.tasks, ...data.unplannedTasks, ...data.extra].find(task => task.id === taskId);
  const linkedView = linkedTask ? linkedTask.capturedDate ? '내 준비' : '할 일'
    : location.hash.includes('-routine-') ? '루틴' : eventId ? '일정' : null;
  const link = taskId || eventId || location.hash.includes('-routine-') ? location.hash : '';
  const todayViews = useMobileViews(linkedView ?? (singlePanel ? '모아보기' : '일정'), planner ? '' : link);
  const plannerViews = useMobileViews(linkedView ?? '모아보기', planner ? link : '');
  const views = planner ? plannerViews : todayViews;
  const overview = (planner || singlePanel) && views.current === '모아보기';
  const page = planner ? '/planner' : '/today';
  const heading = useRef<HTMLHeadingElement>(null);
  const targetEvent = useRef<HTMLButtonElement>(null);
  const lastEvent = useRef<string | null>(null);
  const focused = useRef<string | null>(null);
  const restoreFocus = useRef(false);
  useEffect(() => {
    setNotice(null);
    lastEvent.current = null;
  }, [date, taskId, eventId]);
  useEffect(() => {
    if (!visible) return;
    if (eventId && targetEvent.current && lastEvent.current !== eventId) {
      lastEvent.current = eventId;
      targetEvent.current.focus({ preventScroll: true });
      targetEvent.current.scrollIntoView({ block: 'center' });
    } else if (taskId && focused.current !== location.hash) {
      if (linkedTask) focusRow('task-' + taskId);
      else heading.current?.focus();
    } else if (restoreFocus.current) {
      if (planner) document.getElementById('schedule-selected')?.focus();
      else heading.current?.focus();
    }
    focused.current = taskId ? location.hash : null;
    restoreFocus.current = false;
  }, [taskId, linkedTask, visible, eventId, data?.events, notice, planner]);

  function refreshReflection() {
    setReflectionRevision(current => current + 1);
  }

  function savedTask(task: PersonalTask | null, created: boolean) {
    setTaskFilter({ date, taskId, value: 'all' });
    // A new undated manual task affects neither completion statistics nor reflection candidates.
    // A replay (200), edit, deletion or reminder retry must reconcile against the server.
    const undated = created && task && task.plannedDate === null && task.dueAt === null
      && task.completedAt === null && !task.capturedDate && !task.source;
    if (!undated) setTaskStatsRevision(value => value + 1);
    if (undated && data?.date === seoulDay.format(new Date())) {
      createdUnplanned(task);
    } else {
      // Refresh the day in place. Remounting the AI workbench also discards drafts and re-reads
      // jobs and unrelated routine/reflection targets. Its task choices already come from this day.
      setTaskRevision(value => value + 1);
    }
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
    setDatesExpanded(false);
    if (!calendarFocus.current && matchMedia('(max-width: 640px)').matches) setCalendarOpen(false);
    setNotice(null);
    navigateTo(next ? page + '#date-' + next : page);
  }

  function navigateCalendar(next: string, headingId: string) {
    if (headingId === 'planner-schedule-heading' && matchMedia('(max-width: 640px)').matches) {
      setCalendarOpen(false);
      views.select('일정');
      if (visible && data?.date === next) {
        requestAnimationFrame(() => document.getElementById(headingId)?.focus());
        return;
      }
    }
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

  function manualRow(task: PersonalTask, hidden = false) {
    const undo = !overview && hidden && taskFilter.undo?.id === task.id && taskFilter.undo.version === task.version;
    return <div className="today-item" key={task.id} hidden={hidden && !undo}>
      <ManualTask compact={overview} task={task} day={data?.date ?? accountToday} accountId={accountId} checkSession={checkSession}
        undo={undo} onUpdate={(updated, changed) => {
          replaceTask(updated);
          if (filter === 'all') return;
          // A conflict may move the latest version out of this filter. Keep its explanation visible.
          setTaskFilter(current => {
            if (current.date !== date || current.taskId !== taskId || current.value !== filter) return current;
            if (!changed) return { date, taskId, value: 'all' };
            return { ...current, undo: { id: updated.id, version: updated.version } };
          });
        }}
        edit={() => setEditor({ kind: 'task', item: task })} share={() => setSharingTaskId(task.id)} reload={query.reload} />
    </div>;
  }

  const schedule = data ? [
    ...data.meetings.map(meeting => ({ type: 'meeting' as const, item: meeting })),
    ...data.events.map(event => ({ type: 'event' as const, item: event })),
  ].sort((first, second) => Date.parse(first.item.startsAt) - Date.parse(second.item.startsAt)) : [];
  const addTask = <button type="button" className="team-secondary planner-add-task" aria-label="할 일 추가"
    onClick={() => setEditor({ kind: 'task', item: null })}><MobileIcon name="plus" />할 일<span>추가</span></button>;
  const addEvent = <button className="team-secondary planner-add-event" type="button" aria-label="개인 약속 추가"
    onClick={() => setEditor({ kind: 'event', item: null })}><MobileIcon name="plus" /><span>개인</span>약속<span>추가</span></button>;
  const manualTasks = data?.tasks.filter(task => !task.capturedDate) ?? [];
  const [taskFilter, setTaskFilter] = useState<TaskFilter>({ date, taskId, value: 'all' });
  const filter = taskFilter.value;
  if (taskFilter.date !== date || taskFilter.taskId !== taskId) {
    setTaskFilter({ date, taskId, value: 'all' });
  }
  const unplanned = data?.unplannedTasks.length ?? 0;
  const hasUnplanned = !!(unplanned || data?.unplannedNextCursor);
  const remaining = manualTasks.filter(task => !task.completedAt);
  const completed = manualTasks.length - remaining.length;
  const matches = (task: PersonalTask) => filter === 'all' || !!task.completedAt === (filter === 'done');
  const capturedTasks = data?.tasks.filter(task => !!task.capturedDate) ?? [];
  const otherPreparations = data?.extra.filter(task => task.capturedDate) ?? [];
  const allPreparations = [...capturedTasks, ...otherPreparations];
  const openPreparations = capturedTasks.filter(task => !task.completedAt);
  const showPreview = !schedule.length && (!date || date === accountToday);
  const [preview, setPreview] = useState<RoutinePreview | null>(null);
  const routines = preview?.accountId === accountId && preview.date === data?.date ? preview : null;
  const noPendingItems = !remaining.length && !openPreparations.length &&
    (!showPreview || (routines && !routines.failed && !routines.pending.length));
  const dayName = !date || date === accountToday ? '오늘'
    : date === shiftDate(accountToday, 1) ? '내일' : date === shiftDate(accountToday, -1) ? '어제' : '선택한 날';

  const preparations = new Map<string, PersonalTask[]>();
  const meetingKey = (teamId: string, meetingId: string) => JSON.stringify([teamId, meetingId]);
  const preparationsFor = (meeting: { teamId: string; id: string }) =>
    preparations.get(meetingKey(meeting.teamId, meeting.id));
  for (const task of capturedTasks) {
    const source = task.source;
    if (!source || source.meetingStatus === 'CANCELED' || !data?.labels.has(source.teamId)) continue;
    const key = meetingKey(source.teamId, source.meetingId);
    const group = preparations.get(key) ?? [];
    group.push(task);
    preparations.set(key, group);
  }

  function nextPreparation(task: PersonalTask) {
    if (!task.source) return null;
    const group = preparations.get(meetingKey(task.source.teamId, task.source.meetingId));
    if (!group || group.length < 2) return null;
    const position = group.indexOf(task);
    return <button type="button" className="team-text-button" disabled={query.checking}
      onClick={() => jumpToTask(group[(position + 1) % group.length].id)}>
      같은 회차의 {position + 1 === group.length ? '첫' : '다음'} 준비 ({position + 1}/{group.length})
    </button>;
  }

  function jumpToTask(id: string, view = '내 준비') {
    views.select(view);
    requestAnimationFrame(() => focusRow('task-' + id));
  }

  function jumpToRoutine(id?: string) {
    views.select('루틴');
    if (id) routines?.showAll();
    requestAnimationFrame(() => focusRow(id ? 'routine-' + id : 'routine-heading'));
  }

  function showSavedTask() {
    const target = notice?.task;
    if (!target || !data) return;
    setCalendarOpen(false);
    setNotice(null);
    setTaskFilter({ date, taskId, value: 'all' });
    if ((target.date === null || target.date === data.date) &&
        [...data.tasks, ...data.unplannedTasks, ...data.extra].some(task => task.id === target.id)) {
      jumpToTask(target.id, '할 일');
    } else {
      navigateTo(page + '#' + (target.date ? 'date-' + target.date + '-' : '') + 'task-' + target.id);
    }
  }

  const meetingPreview = data && !query.checking && data.meetings.length > 0 && <MeetingPreview
    meetings={schedule.flatMap(entry => entry.type === 'meeting' ? [entry.item] : [])}
    first={schedule[0].item} day={data.date} labels={data.labels} preparationsFor={preparationsFor} jump={jumpToTask} />;
  const navigation = views.navigation('오늘 보기', ['일정', '할 일', '내 준비', '루틴', '회고', '통계', 'AI 초안', '내 파일'], {
    onChange: () => setCalendarOpen(false), shortcuts: true,
  });

  return <>
    <div className="planner-top day-planner" hidden={planner} data-view={views.current} data-selected-day={!!date}
      data-summary={overview && !date && !calendarOpen || undefined}>
      <div className="team-page-heading">
        <div>
          <h1 ref={heading} tabIndex={-1}>{dayName}</h1>
          {visible && data && <time className="today-date" dateTime={data.date}>
            {dateFormat.format(new Date(data.date + 'T00:00:00+09:00'))} · 서울 기준
          </time>}
          {visible && data && <span className="planner-weekday">{weekday.format(new Date(data.date))} · 서울</span>}
          {overview && data && <button type="button" className="short-date" disabled={!visible}
            aria-label="날짜 이동" aria-expanded={datesExpanded} onClick={() => setDatesExpanded(open => !open)}>
            {Number(data.date.slice(5, 7))}월 {Number(data.date.slice(8))}일<MobileIcon name="right" />
          </button>}
        </div>
      </div>
      {data && !calendarOpen && (!singlePanel || overview) &&
        <WeekStrip date={data.date} disabled={!visible} onChange={next => chooseDay(next === accountToday ? null : next)} />}
      {visible && data && singlePanel && <div className="planner-compact-actions" {...views.panel('일정', '할 일', '내 준비', '모아보기')}>
        {addTask}{addEvent}
        {!planner && overview && !calendarOpen && <details className="today-tools" onKeyDown={event => {
          if (event.key === 'Escape' && event.currentTarget.open) {
            event.currentTarget.open = false;
            event.currentTarget.querySelector('summary')?.focus();
          }
        }}>
          <summary>오늘 도구<MobileIcon name="right" /></summary>
          <div className="today-tools-options">{navigation}</div>
        </details>}
      </div>}
      {active && <FocusTimer compact key={accountId} accountId={accountId} checkSession={checkSession}
        today={visible && data ? data : undefined} />}
      <div className="view-panel" {...views.panel('일정', '모아보기')}>
        {(!singlePanel || views.current === '일정' || overview) && <TodayLiveStages active={active} checkSession={checkSession} />}
      </div>
      {data && <div className="planner-date-nav" data-expanded={calendarOpen} aria-label="날짜 이동">
        <button className="team-secondary" type="button" aria-label="이전 날짜" disabled={!visible || data.date === '0001-01-01'}
          onClick={() => chooseDay(shiftDate(data.date, -1))}>‹</button>
        <label><span>볼 날짜</span><input type="date" min="0001-01-01" max="9999-12-31" value={data.date} disabled={!visible}
          onChange={event => { if (event.target.value && event.target.validity.valid) chooseDay(event.target.value); }} /></label>
        <button className="team-secondary" type="button" aria-label="다음 날짜" disabled={!visible || data.date === '9999-12-31'}
          onClick={() => chooseDay(shiftDate(data.date, 1))}>›</button>
        <button className="team-secondary" type="button" disabled={!date} onClick={() => chooseDay(null)}>오늘로</button>
        <button className="team-secondary" type="button" aria-label="월간 캘린더" aria-expanded={calendarOpen}
          onClick={() => setCalendarOpen(open => !open)}><MobileIcon name="today" /><span>월간 캘린더</span></button>
      </div>}
    </div>
    {!planner && calendarOpen && visible && data && <PlannerCalendar key={accountId + data.date.slice(0, 7)}
      selected={data.date} today={accountToday} revision={aiRevision}
      chooseDay={next => navigateCalendar(next, 'planner-schedule-heading')}
      browseMonth={next => navigateCalendar(next, 'planner-calendar-month')} checkSession={checkSession}/>}
    <div className={planner ? 'schedule-board' : 'schedule-pass'}>
    {planner && <dashboard.Screen cache={summary} fallback={<p role="status">일정표를 불러오고 있어요.</p>}
      active={active} selected={date ?? accountToday} today={accountToday} period={period} setPeriod={setPeriod}
      accountId={accountId} revision={reflectionRevision + taskStatsRevision + aiRevision} checkSession={checkSession}
      view={views.current} onView={views.select} onDate={chooseDay} actions={visible && <>{addTask}{addEvent}</>} />}
    <div className="schedule-content">
    {(query.loading || (!error && !visible)) && <p role="status">{planner ? '이 날짜의' : '오늘'} 목록을 불러오고 있어요.</p>}
    {!!error && !query.checking && <section className="team-card">
      <p role="alert">{planner ? '이 날짜의' : '오늘'} 목록을 불러오지 못했어요. {teamErrorMessage(error)}</p>
      <button className="team-secondary" type="button" onClick={() => {
        restoreFocus.current = true;
        query.reload();
      }}>{planner ? '목록' : '오늘'} 다시 불러오기</button>
      {date && <button className="team-secondary" type="button" onClick={() => chooseDay(null)}>오늘 보기</button>}
    </section>}
    {active && notice && <p className="team-message planner-notice" role="status">
      {notice.message}
      {notice.task && <>
        {notice.task.date !== data?.date && <span>{notice.task.date ?? '날짜 미정'}</span>}
        <button type="button" disabled={!visible} className="team-text-button" onClick={showSavedTask}>저장한 할 일 보기</button>
      </>}
      {notice.event && <> <time className="saved-event-date" dateTime={notice.event.date}>{notice.event.date} · 서울 기준</time>{' '}
        <button type="button" className="team-text-button" onClick={() => {
          const target = notice.event;
          if (!target) return;
          setNotice(null);
          navigateTo(page + '#date-' + target.date + '-event-' + target.id);
        }}>저장한 약속 보기</button>
      </>}
    </p>}
    {visible && eventId && data && !data.events.some(item => item.id === eventId) &&
      <p role="status" className="team-message">이 날짜에 해당 약속이 없어요. 현재 목록을 확인해 주세요.</p>}
    {data && <div className="planner-body" data-overview={overview || undefined} hidden={!visible} data-mobile-hidden={!planner && calendarOpen && visible || undefined}>
      {taskId && ![...data.tasks, ...data.extra, ...data.unplannedTasks].some(task => task.id === taskId) &&
        <p role="alert" className="team-message">이 할 일이나 준비를 열 수 없어요.</p>}
      {!planner && singlePanel && !overview && <button type="button" className="team-text-button overview-back" onClick={() => {
        setTaskFilter({ date, taskId, value: 'all' });
        views.select('모아보기');
        requestAnimationFrame(() => {
          heading.current?.focus({ preventScroll: true });
          window.scrollTo({ top: 0 });
        });
      }}><MobileIcon name="right" />모아보기</button>}
      {!planner && !overview && navigation}
      {!planner && overview && schedule.length > 3 && meetingPreview}
      <div className="today-columns" {...views.panel('일정', '할 일', '내 준비', '모아보기')}
        data-schedule-first={overview && !manualTasks.length || undefined}>
        <section className="team-card today-tasks" aria-label="할 일" {...views.panel('할 일', '모아보기')} data-view-anchor="할 일">
          <div className="today-task-heading">
            <h2><MobileIcon name="checkList" />할 일
              {overview && manualTasks.length > 0 && <small aria-label={`개인 할 일 ${manualTasks.length}건 중 ${completed}건 완료`}>{completed} / {manualTasks.length}</small>}
            </h2>
            {overview && <button className="team-text-button overview-link" type="button" aria-label={`내 준비 ${capturedTasks.length}건 보기`} onClick={() => views.goTo('내 준비')}>
              내 준비{capturedTasks.length > 0 && ' ' + capturedTasks.length + '건'}<MobileIcon name="right" /></button>}
            {!overview && hasUnplanned && <button type="button" className="team-text-button jump-unplanned" onClick={() => {
              setTaskFilter({ date, taskId, value: 'all' });
              requestAnimationFrame(() => {
                const heading = document.getElementById('unplanned-heading');
                heading?.focus({ preventScroll: true });
                heading?.scrollIntoView({ block: 'start' });
              });
            }}>날짜 미정 {unplanned}{data.unplannedNextCursor && '+'}건 ↓</button>}
            {!planner && (!singlePanel || views.current === '할 일') && addTask}
          </div>
          {!overview && <>
            {data.progress.total > 0 && <progress className="task-progress" aria-label="할 일 완료"
              max={data.progress.total} value={data.progress.done} />}
            {data.progress.total > 0 && <p className="team-meta">날짜별 진행률 {data.progress.done} / {data.progress.total} 완료
              {data.progress.total > manualTasks.length && ' · 내 준비 포함'}
            </p>}
            {data.progress.total > manualTasks.length && manualTasks.length > 1 && <h3 className="personal-heading">개인 할 일</h3>}
            {(manualTasks.length > 1 || filter !== 'all') && <ChoiceBar label="이 날짜의 개인 할 일" value={filter}
              onChoose={value => setTaskFilter({ date, taskId, value })} options={[
                { id: 'all', label: '전체', count: manualTasks.length },
                { id: 'open', label: '남은 일', count: remaining.length },
                { id: 'done', label: '완료', count: completed },
              ]} />}
          </>}
          {manualTasks.map((task, index) => manualRow(task, overview ? index >= 3 : !matches(task)))}
          {!manualTasks.length ? <div className="planner-empty">
            <p>{date ? '이 날짜에 할 일이 없어요.' : '오늘 할 일이 없어요.'}</p>
            <button type="button" className="team-text-button empty-shortcut" onClick={() => setEditor({ kind: 'task', item: null })}>
              할 일 적기<MobileIcon name="right" /></button>
          </div> : !overview && !manualTasks.some(matches) && <p role="status">
            {filter === 'open' ? '남은 개인 할 일이 없어요.' : '완료한 개인 할 일이 없어요.'}
          </p>}
          {overview && (manualTasks.length > 3 || hasUnplanned) &&
            <button type="button" className="team-text-button overview-link task-more" onClick={() => views.goTo('할 일')}>
              할 일 전체 {manualTasks.length}건{hasUnplanned && <> · 날짜 미정 {unplanned}{data.unplannedNextCursor && '+'}건</>}<MobileIcon name="right" />
            </button>}
          {hasUnplanned && <section hidden={overview || filter !== 'all'} aria-label="날짜 미정 할 일" className="planner-subsection">
            <h2 id="unplanned-heading" tabIndex={-1}>날짜 미정 할 일</h2>
            {data.unplannedTasks.map(task => manualRow(task))}
            {data.unplannedNextCursor && <button type="button" className="team-secondary"
              disabled={!active || more.busy || query.checking} onClick={loadMore}>날짜 미정 할 일 더 보기</button>}
            {more.error != null && <p role="alert">{teamErrorMessage(more.error)}</p>}
          </section>}
          {data.extra.filter(task => !task.capturedDate).map(task => manualRow(task, overview || !matches(task)))}
        </section>
        <section {...views.panel('일정', '모아보기')} data-view-anchor="일정" className="team-card today-schedule" aria-label={date ? '선택한 날짜 일정' : '오늘 일정'}>
          <div className="today-task-heading">
            <h2 id="planner-schedule-heading" tabIndex={-1}><MobileIcon name="today" />{data.date === accountToday
              ? '오늘 일정' : Number(data.date.slice(8)) + '일 일정'}</h2>
            {!planner && !singlePanel && addEvent}
            {overview && schedule.length > 0 && <button className="team-text-button overview-link" type="button" onClick={() => views.goTo('일정')}>
              일정 전체 {schedule.length}건<MobileIcon name="right" /></button>}
          </div>
          {!query.checking && data.meetings.some(item => !data.labels.has(item.teamId)) &&
            <button type="button" className="team-text-button" onClick={query.reload}>팀 이름 다시 확인</button>}
          {!overview && meetingPreview}
          {schedule.length ? <ul>
            {schedule.map((entry, index) => {
              const matching = entry.type === 'meeting' ? preparationsFor(entry.item) : undefined;
              const remaining = matching?.filter(task => !task.completedAt).length;
              const preparation = matching && (remaining === matching.length
                ? '내 목록에 담은 준비 ' + matching.length + '건' : preparationLabel(matching));
              return <li key={entry.type + entry.item.id} data-kind={entry.type} hidden={overview && index >= 3}>
                <div className="schedule-line">
                  <span id={'schedule-time-' + entry.type + entry.item.id}>
                    <DayTime value={entry.item.startsAt} date={data.date} />
                    {!overview && entry.type === 'event' && entry.item.endsAt && <> – <DayTime value={entry.item.endsAt} date={data.date} /></>}
                  </span>
                  <span className="team-role" id={'source-' + entry.type + entry.item.id}>
                    {entry.type === 'meeting' ? (query.checking ? '팀 확인 중' : data.labels.get(entry.item.teamId) ?? '팀 이름 확인 불가') : '개인 약속'}
                  </span>
                </div>
                <div className="today-schedule-actions">
                  {entry.type === 'meeting' ? <a className="team-text-link" id={'meeting-title-' + entry.item.id} aria-describedby={'source-meeting' + entry.item.id} href={meetingPath(entry.item.teamId, entry.item.id)}><span>{entry.item.title}</span></a>
                    : <button className="team-text-button planner-event-title" type="button" aria-label={entry.item.title + ' 편집'} ref={eventId === entry.item.id ? targetEvent : null}
                      onClick={() => setEditor({ kind: 'event', item: entry.item })}><span>{entry.item.title}</span></button>}
                  {matching && <button type="button" className="team-text-button preparation-jump" disabled={query.checking}
                    aria-label={preparation}
                    aria-describedby={['source-meeting', 'meeting-title-', 'schedule-time-meeting'].map(prefix => prefix + entry.item.id).join(' ')}
                    onClick={() => jumpToTask(preparationTarget(matching))}>
                    {overview ? (remaining ? '준비 ' + remaining + '건' : '준비 완료') : preparation}
                    <MobileIcon name="right" />
                  </button>}
                  {entry.type === 'event' && <ItemReminder key={entry.item.version} kind="PERSONAL_EVENT" id={entry.item.id} />}
                </div>
                {entry.type === 'event' && entry.item.memo && <p className="planner-memo">{entry.item.memo}</p>}
              </li>;
            })}
          </ul> : <>
            <div className="planner-empty">
              <p>{date ? '예정된 일정이 없어요.' : '오늘 예정된 일정이 없어요.'}</p>
              <button type="button" className="team-text-button empty-shortcut" onClick={() => setEditor({ kind: 'event', item: null })}>
                개인 약속 잡기<MobileIcon name="right" /></button>
            </div>
            {showPreview
              ? <RemainingDay date={data.date} tasks={openPreparations} routines={routines} labels={query.checking ? undefined : data.labels}
                openPreparation={jumpToTask} openRoutine={jumpToRoutine} />
              : !!openPreparations.length && <p className="team-meta">‘내 준비’에 {openPreparations.length}건이 남아 있어요.</p>}
            {noPendingItems && <p className="team-meta">시작 시간이 있는 개인 약속과 팀 모임이 여기에 표시돼요.</p>}
            {remaining.length > 0 && <button type="button" className="team-text-button empty-shortcut"
              onClick={() => {
                setTaskFilter({ date, taskId, value: 'open' });
                jumpToTask(remaining[0].id, '할 일');
              }}>남은 개인 할 일 {remaining.length}건 보기<MobileIcon name="right" /></button>}
          </>}
        </section>
        <section className="team-card today-preparations" aria-label="내 준비" {...views.panel('내 준비')}>
          <h2><MobileIcon name="team" />내 준비</h2>
          {!allPreparations.length && <>
            <p>{date ? '이 날짜에 담긴 준비가 없어요.' : '오늘 목록에 담긴 준비가 없어요.'}</p>
            {!date && <a className="team-text-link empty-shortcut" href="/teams">팀에서 회차 준비 찾기<MobileIcon name="right" /></a>}
          </>}
          {!query.checking && allPreparations.some(task => task.source && !data.labels.has(task.source.teamId)) &&
            <button type="button" className="team-text-button" onClick={query.reload}>소속 팀 다시 확인</button>}
          {allPreparations.map((task, index) => <div className="today-item" key={task.id}>
            {index === capturedTasks.length && <h2 className="today-selected">
              {otherPreparations.every(item => item.completedAt) ? '지난 완료' : '다른 날짜의 준비'}
            </h2>}
            <TodayTask task={task} day={data.date} teamLabel={!query.checking && task.source ? data.labels.get(task.source.teamId) : undefined} accountId={accountId} checkSession={checkSession}
              onUpdate={replaceTask} trackEditing={trackEditing} reload={query.reload} share={() => setSharingTaskId(task.id)}
              nextPreparation={index < capturedTasks.length && nextPreparation(task)} />
          </div>)}
        </section>
      </div>
      {!planner && overview && <>
        <button className="overview-reflection team-card" type="button" onClick={() => views.goTo('회고')}>
          하루 회고<span>{data.date > accountToday ? '기록 보기' : '남은 일 넘기기'}<MobileIcon name="right" /></span>
        </button>
      </>}
      <div className="planner-day-sections" key={data.date} {...views.panel('루틴', '회고')}>
        <div className="view-panel" {...views.panel('루틴')}>
          <RoutinePanel date={data.date} editable={!date || data.date === accountToday} accountId={accountId} checkSession={checkSession}
            onChange={refreshReflection} dataRevision={aiRevision} onPreview={showPreview ? setPreview : undefined} />
        </div>
        <div className="view-panel" {...views.panel('회고')}>
          <ReflectionPanel drafts={drafts} schedule={schedule.map(({ item, type }) => ({
            id: item.id, title: item.title, startsAt: item.startsAt, origin: type === 'meeting' ? data.labels.get(item.teamId) ?? '팀 회차' : '개인 약속',
          }))} date={data.date} editable={(!date || data.date <= accountToday) && data.date !== '9999-12-31'}
            accountId={accountId} checkSession={checkSession} reloadToday={() => { query.reload(); refreshReflection(); }} dataRevision={reflectionRevision + taskStatsRevision} />
        </div>
      </div>
      <div className="view-panel" {...views.panel('통계')}>
        <WeeklyStats key={data.date} date={data.date} compact={planner} checkSession={checkSession} revision={reflectionRevision + taskStatsRevision} />
      </div>
      <div className="view-panel" {...views.panel('AI 초안')}>
        {visible && <AiPanel fileEntry={fileEntry.read} selectedView={views.current === 'AI 초안' && (planner || !calendarOpen)} key={accountId} accountId={accountId} date={data.date} dataRevision={reflectionRevision} targets={[
          ...[...data.tasks,...data.unplannedTasks].filter((t,i,a)=>!t.source && a.findIndex(x=>x.id===t.id)===i).map(t=>({...t,resource:'TASK' as const})),
          ...data.events.map(e=>({...e,resource:'EVENT' as const}))]} onApplied={()=>{setAiRevision(v=>v+1);refreshReflection();}}/>}
      </div>
      <div className="view-panel" {...views.panel('내 파일')}>
        <AttachmentPanel fileEntry={fileEntry} context={{ kind: 'personal' }} accountId={accountId} verified={visible && !query.checking}
          pageChecking={query.checking} checkSession={checkSession} />
      </div>
    </div>}
    </div>
    </div>
    {editor && active && data && <PlannerEditor kind={editor.kind} item={editor.item} date={data.date} today={accountToday} accountId={accountId}
      checkSession={checkSession} close={() => setEditor(null)} onSaved={(message, saved, created) => {
        if (saved) views.select(editor.kind === 'task' ? '할 일' : '일정');
        setCalendarOpen(false);
        setEditor(null);
        const day = saved && 'startsAt' in saved ? seoulDay.format(new Date(saved.startsAt)) : null;
        const task = saved && 'plannedDate' in saved ? saved : null;
        setNotice({ message,
          task: task ? { id: task.id, date: plannedOn(task, data.date) ? data.date :
            task.plannedDate ?? (task.dueAt ? seoulDay.format(new Date(task.dueAt)) : null) } : undefined,
          event: saved && day && day !== data.date ? { date: day, id: saved.id } : undefined });
        restoreFocus.current = true;
        if (editor.kind === 'task') savedTask(task, !!created);
        else { query.reload(); refreshReflection(); }
      }} />}
    {sharingTaskId && active && <TaskShareDialog taskId={sharingTaskId} accountId={accountId} checkSession={checkSession}
      onClose={() => setSharingTaskId(null)} />}
  </>;
}
