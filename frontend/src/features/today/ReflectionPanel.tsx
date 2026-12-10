import { useCallback, useRef, useState } from 'react';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { getReflection, getWeek, saveReflection } from './routineApi';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

export function ReflectionPanel({ date, editable, accountId, checkSession, reloadToday, dataRevision }: {
  date: string; editable: boolean; accountId: string; checkSession: () => void; reloadToday: () => void; dataRevision: number;
}) {
  const read = useCallback(async (signal: AbortSignal) => {
    const [view, week] = await Promise.all([getReflection(date, signal), getWeek(date, signal)]);
    return { view, week };
  }, [date]);
  const query = useTeamQuery(read, true, checkSession, true, dataRevision);
  const action = useTeamAction(checkSession);
  const [draft, setDraft] = useState<string | null>(null);
  const [target, setTarget] = useState<string | null>(null);
  const [selected, setSelected] = useState<Map<string, number>>(new Map());
  const [notice, setNotice] = useState('');
  const pending = useRef<{ body: string; key: string } | null>(null);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const nextDate = new Date(Date.parse(date + 'T12:00:00Z') + 86400000).toISOString().slice(0, 10);
  const note = draft ?? data?.view.reflection?.note ?? '';
  const targetDate = target ?? data?.view.reflection?.targetDate ?? nextDate;
  const currentSelection = new Map(data?.view.candidates.filter(task => selected.get(task.id) === task.version)
    .map(task => [task.id, task.version]));
  const selectionChanged = selected.size !== currentSelection.size;

  function save() {
    if (!targetDate || targetDate < nextDate || query.checking || error || selectionChanged) return;
    const payload = { note: note || null, targetDate, moveTasks: [...currentSelection].map(([taskId, expectedVersion]) => ({ taskId, expectedVersion })) };
    const body = JSON.stringify(payload);
    if (pending.current?.body !== body) pending.current = { body, key: crypto.randomUUID() };
    const key = pending.current.key;
    void action.run(async signal => {
      try {
        const reflection = await saveReflection(accountId, date, payload, key, signal);
        if (signal.aborted) return;
        query.update(previous => ({ ...previous, view: { reflection, candidates: previous.view.candidates.filter(
          task => !reflection.movedTaskIds.includes(task.id),
        ) } }));
        setSelected(new Map());
        setDraft(current => current === draft ? null : current);
        setTarget(current => current === target ? null : current);
        pending.current = null;
        setNotice('회고를 저장했어요.');
        query.reload();
        reloadToday();
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError && [404, 409].includes(error.status)) {
          setSelected(new Map());
          query.reload();
        }
        throw error;
      }
    });
  }

  return <section className="team-card planner-section" aria-labelledby="reflection-heading">
    <h2 id="reflection-heading">회고와 이월</h2>
    {!data && !error && <p role="status">회고를 불러오고 있어요.</p>}
    {error != null && <div><p className="team-error" role="alert">회고를 불러오지 못했어요.</p>
      <button className="team-secondary" type="button" onClick={query.reload}>회고 다시 불러오기</button></div>}
    {data && !error && <>
      {editable ? <form className="planner-form" onSubmit={event => { event.preventDefault(); save(); }}>
        <label htmlFor="reflection-note">회고 메모</label>
        <textarea id="reflection-note" value={note} rows={3} maxLength={1000} onChange={event => setDraft(event.target.value)} />
        <label htmlFor="reflection-target">이월 날짜</label>
        <input id="reflection-target" type="date" min={nextDate} max="9999-12-31" required value={targetDate}
          onChange={event => setTarget(event.target.value)} />
        {data.view.candidates.length ? <fieldset className="planner-fields"><legend>이월할 미완료</legend>
          {data.view.candidates.map(task => <div key={task.id}>
            <label className="today-check"><input type="checkbox" checked={currentSelection.has(task.id)}
              disabled={action.busy || query.checking || (currentSelection.size >= 50 && !currentSelection.has(task.id))} onChange={event => {
                const next = new Map(currentSelection);
                if (event.target.checked) next.set(task.id, task.version);
                else next.delete(task.id);
                setSelected(next);
              }} />{task.title}</label>
            <p className="team-meta">{task.dueAt ? <>기한 <SeoulDate value={task.dueAt} /></> : '기한 미정'}</p>
          </div>)}
        </fieldset> : <p>이월할 미완료가 없어요.</p>}
        {selectionChanged && <div>
          <p role="status">변경된 할 일이 있어요. 이월할 항목을 다시 골라 주세요.</p>
          <button type="button" className="team-secondary" disabled={query.checking || action.busy}
            onClick={() => setSelected(currentSelection)}>변경된 선택 해제</button>
        </div>}
        <div className="team-actions"><button className="team-primary" disabled={action.busy || query.checking || !targetDate || selectionChanged}>
          회고와 이월 저장
        </button></div>
      </form> : <p>이 날짜의 회고는 당일 이후 작성할 수 있어요.</p>}
      {data.view.reflection && <p className="team-meta">이월한 할 일 {data.view.reflection.movedTaskIds.length}건</p>}
      <details className="meeting-help"><summary>주간 완료 기록</summary>
        <ul className="team-rows">{data.week.days.map(day => <li key={day.date}>
          <time dateTime={day.date}>{day.date}</time> · 할 일 완료 {day.completed}건 · 루틴 완료 {day.routineCompleted}건
        </li>)}</ul>
      </details>
    </>}
    {notice && <p role="status">{notice}</p>}
    {action.error != null && <p className="team-error" role="alert">{action.error instanceof TeamApiError && [404, 409].includes(action.error.status)
      ? '할 일이 바뀌었어요. 최신 목록에서 이월할 항목을 다시 골라 주세요.' : teamErrorMessage(action.error)}</p>}
  </section>;
}
