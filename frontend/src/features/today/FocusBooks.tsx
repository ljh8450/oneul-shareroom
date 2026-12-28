import { useEffect, useMemo, useState } from 'react';
import { readTeamJson } from '../../shared/api/http';
import { withTimeout } from '../../shared/api/session';
import type { StudyMe } from '../study/types';
import type { Today } from './todayApi';
import type { Allocation } from './useFocusGoal';
import reader from './reader.svg';

export type Tasks = Pick<Today, 'date' | 'tasks'>;
type Choice = { key: string; id: string };
type Load = { key: string; request: { attempt: number } | null; today: Tasks | null };

// Keep the chosen id across Today and Study in this tab. Never persist task text.
function previous(key: string) {
  try { return sessionStorage.getItem(key) ?? ''; } catch { return ''; }
}

export function useBookChoice(accountId: string, me: StudyMe | undefined, today: Tasks | undefined,
    open: boolean, active: boolean) {
  const date = me?.date;
  const key = 'shareroom:book:' + accountId + ':' + date;
  const [choice, setChoice] = useState<Choice | null>(null);
  const [load, setLoad] = useState<Load | null>(null);
  const [attempt, retry] = useState(0);
  const id = active ? me?.session?.taskId ?? '' : choice?.key === key ? choice.id : date ? previous(key) : '';
  const direct = today?.date === date && !(open && attempt) ? today : undefined;
  useEffect(() => { if (!open) retry(0); }, [open]);
  // Each opening must await its own list. A closed picker may reuse titles,
  // but stale tasks must never become editable while a newer read is pending.
  const request = useMemo(() => open ? { attempt } : null, [open, attempt]);
  const loaded = load?.key === key && (!open || load.request === request) ? load.today : undefined;
  const tasks = direct?.tasks ?? loaded?.tasks;
  const need = !!date && !direct && (open || !!id);
  const fetchTasks = need && loaded === undefined;
  useEffect(() => {
    if (!fetchTasks) return;
    const controller = new AbortController();
    withTimeout(controller.signal, 12000, signal =>
      readTeamJson<Tasks>('/api/today?pagedUnplanned=true', signal, accountId))
      .then(result => {
        if (!controller.signal.aborted) setLoad({ key, request, today: result.date === date ? result : null });
      }, () => { if (!controller.signal.aborted) setLoad({ key, request, today: null }); });
    return () => controller.abort();
  }, [fetchTasks, key, accountId, date, request]);

  function select(value: string) {
    setChoice({ key, id: value });
    try {
      if (value) sessionStorage.setItem(key, value);
      else sessionStorage.removeItem(key);
    } catch { /* In-memory selection is still available. */ }
  }
  const title = tasks?.find(task => task.id === id)?.title;
  return { id, title, tasks, select, failed: need && loaded === null, retry: () => retry(n => n + 1) };
}

export function bookTime(seconds: number) {
  if (seconds > 0 && seconds < 60) return seconds + '초';
  const min = Math.floor(seconds / 60);
  return (min < 60 ? '' : Math.floor(min / 60) + '시간') + (min < 60 || min % 60 ? (min >= 60 ? ' ' : '') + min % 60 + '분' : '');
}

export function taskTimes(me: StudyMe, elapsed: number) {
  const values = { ...me.taskSeconds };
  const id = me.session?.taskId;
  if (id && elapsed) values[id] = (values[id] ?? 0) + elapsed;
  return values;
}

export function BookStack({ me, elapsed, tasks, goal, selectedId, change, busy }: {
  me: StudyMe; elapsed: number; tasks?: Tasks['tasks']; goal: number; selectedId: string; change: () => void; busy: boolean;
}) {
  const [expanded, expand] = useState(false);
  const total = me.week[6] + elapsed;
  const gap = goal * 60 - total;
  const titles = new Map(tasks?.map(item => [item.id, item.title]));
  const values = Object.entries(taskTimes(me, elapsed)).filter(([, time]) => time > 0);
  const loose = total - values.reduce((sum, [, time]) => sum + time, 0);
  if (loose > 0) values.push(['', loose]);
  const books = values.sort(([a, t1], [b, t2]) =>
    Number(!!selectedId && b === selectedId) - Number(!!selectedId && a === selectedId) || t2 - t1);
  return <header className="book-summary">
    <div className="book-heading"><h2>오늘의 집중</h2><strong>{bookTime(total)}</strong></div>
    <div className="book-stack" aria-label="오늘 할 일별 집중">
      <img src={reader} alt=""/>
      {books.length === 0 && <span className="book-empty">첫 집중을 시작해 보세요</span>}
      {(expanded ? books : books.slice(0, 3)).map(([id, seconds]) => {
        const title = id ? titles.get(id) ?? '연결한 할 일' : '자유 집중';
        return <span className="focus-spine" key={id} aria-current={!!id && selectedId === id}
          style={{ width: (79 + Math.min(21, seconds / 180)) + '%' }}>
          <b title={title}>{title}</b><small>{bookTime(seconds)}</small>
        </span>;
      })}
    </div>
    {books.length > 3 && <button type="button" className="book-more team-text-button" aria-expanded={expanded}
      onClick={() => expand(!expanded)}>{expanded ? '세 권만 보기' : '나머지 ' + (books.length - 3) + '권 보기'}</button>}
    <button type="button" className="book-goal" onClick={change} disabled={busy} aria-haspopup="dialog">
      <span>{gap <= 0 ? '오늘 목표 달성 ✦' : '목표까지 ' + bookTime(gap)}</span>
      <span>목표 {bookTime(goal * 60)} ﹀</span>
      <i><i style={{ width: Math.min(100, 100 * total / (goal * 60)) + '%' }}/></i>
    </button>
  </header>;
}

export function TaskChoices({ selection, me, allocations, close }: {
  selection: ReturnType<typeof useBookChoice>; me: StudyMe; allocations?: Allocation; close: () => void;
}) {
  const { tasks, failed, id, select, retry } = selection;
  function choose(value: string) { select(value); close(); }
  return <>
    <h2 id="focus-title">이어 할 일</h2>
    <p>오늘 할 일에 집중 시간을 기록해요. 친구에게는 제목이 보이지 않아요.</p>
    <div className="book-list">
      {failed ? <button type="button" onClick={retry}>할 일 다시 불러오기</button>
        : !tasks ? <span role="status">오늘 할 일을 불러오고 있어요.</span>
        : tasks.length === 0 ? <span>오늘 목록에 할 일을 추가하면 여기에 보여요.</span>
        : tasks.map(task =>
          <button type="button" key={task.id} aria-pressed={task.id === id} onClick={() => choose(task.id)}>
            <span>{task.title}{task.completedAt && ' · 완료'}</span>
            <small>{bookTime(me.taskSeconds?.[task.id] ?? 0)}
              {allocations?.[task.id] && <span>예상 {bookTime(allocations[task.id] * 60)}</span>}
            </small>
          </button>)}
    </div>
    <div className="team-actions">
      <button type="button" className="team-secondary" onClick={close}>취소</button>
      <button type="button" className="team-primary" onClick={() => choose('')}>연결 없이 집중</button>
    </div>
  </>;
}
