import { useOpeningPanels } from './openingPanels';
import { useCallback, useEffect, useRef, useState } from 'react';
import { DayTime } from '../../shared/ui/SeoulDate';
import { getReflection, saveReflection } from './routineApi';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

function jumpTo(id: string) {
  const section = document.getElementById(id);
  section?.focus({ preventScroll: true });
  section?.scrollIntoView({ block: 'start' });
}

export type ReflectionDraft = {
  note: string | null; target: string | null; focus: string[] | null; selected: Map<string, number>;
};

export function ReflectionPanel({ schedule, date, editable, accountId, checkSession, reloadToday, dataRevision, drafts }: {
  drafts: Map<string, ReflectionDraft>;
  schedule: {id: string; title: string; startsAt: string; origin: string}[];
  date: string; editable: boolean; accountId: string; checkSession: () => void; reloadToday: () => void; dataRevision: number;
}) {
  const panel = useOpeningPanels();
  const read = useCallback((signal: AbortSignal) => panel('reflection', signal, () => getReflection(date, signal), date, accountId),
    [date, accountId, panel]);
  // The day panel remounts on date changes. Keep edits only in this account's mounted workspace.
  const key = accountId + '/' + date;
  const [focus, setFocus] = useState<string[] | null>(() => drafts.get(key)?.focus ?? null);
  const query = useTeamQuery(read, true, checkSession, true, dataRevision);
  const action = useTeamAction(checkSession);
  const [draft, setDraft] = useState<string | null>(() => drafts.get(key)?.note ?? null);
  const [target, setTarget] = useState<string | null>(() => drafts.get(key)?.target ?? null);
  const [selected, setSelected] = useState<Map<string, number>>(() => drafts.get(key)?.selected ?? new Map());
  useEffect(() => {
    if (draft !== null || target !== null || focus || selected.size) {
      drafts.set(key, { note: draft, target, focus, selected });
    } else drafts.delete(key);
  }, [drafts, key, draft, target, focus, selected]);
  const [notice, setNotice] = useState('');
  const pending = useRef<{ body: string; key: string } | null>(null);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const nextDate = new Date(Date.parse(date + 'T12:00:00Z') + 86400000).toISOString().slice(0, 10);
  const note = draft ?? data?.reflection?.note ?? '';
  const targetDate = target ?? data?.reflection?.targetDate ?? nextDate;
  const currentSelection = new Map(data?.candidates.filter(task => selected.get(task.id) === task.version)
    .map(task => [task.id, task.version]));
  const picked = focus ?? data?.reflection?.scheduleIds ?? [];
  const scheduleIds = schedule.filter(item => picked.includes(item.id)).map(item => item.id);
  const moved = data?.reflection?.movedTaskIds.length ?? 0;
  const selectionChanged = selected.size !== currentSelection.size;

  function save() {
    if (!targetDate || targetDate < nextDate || query.checking || error || selectionChanged) return;
    const payload = { scheduleIds, note: note || null, targetDate, moveTasks: [...currentSelection].map(([taskId, expectedVersion]) => ({ taskId, expectedVersion })) };
    const body = JSON.stringify(payload);
    if (pending.current?.body !== body) pending.current = { body, key: crypto.randomUUID() };
    const key = pending.current.key;
    void action.run(async signal => {
      try {
        const reflection = await saveReflection(accountId, date, payload, key, signal);
        if (signal.aborted) return;
        query.update(previous => ({ reflection, candidates: previous.candidates.filter(
          task => !reflection.movedTaskIds.includes(task.id),
        ) }));
        setFocus(null);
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
          reloadToday();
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
      {editable ? <form className="planner-form reflection-form" onChange={() => setNotice('')}
        onSubmit={event => { event.preventDefault(); save(); }}>
        {(schedule.length > 0 || data.candidates.length > 0 || !!moved) && <div className="reflection-jumps" role="group" aria-label="회고 바로가기">
          {schedule.length > 0 && <button type="button" onClick={() => jumpTo('review-events')}>일정 선택 <b>{scheduleIds.length}/{schedule.length}</b></button>}
          {data.candidates.length > 0 && <button type="button" onClick={() => jumpTo('move-options')}>이월 후보 <b>{data.candidates.length}개</b></button>}
          {!!moved && <button type="button" onClick={() => jumpTo('moved-tasks')}>이월 기록 <b>{moved}개</b></button>}
        </div>}
        <label htmlFor="reflection-note">회고 메모</label>
        <textarea id="reflection-note" placeholder="기억할 점이나 다음에 바꾸고 싶은 점" value={note} rows={3} maxLength={1000} onChange={event => setDraft(event.target.value)} />
        {schedule.length > 0 && <fieldset tabIndex={-1} id="review-events" className="planner-fields reflection-items">
          <legend>돌아볼 일정 · {scheduleIds.length ? scheduleIds.length + '개 선택' : '하루 전체'}</legend>
          {schedule.map(item => <label className="today-check" key={item.id}>
            <input type="checkbox" checked={scheduleIds.includes(item.id)} disabled={action.busy || (scheduleIds.length >= 50 && !scheduleIds.includes(item.id))}
              onChange={e => setFocus(e.target.checked ? [...scheduleIds, item.id] : scheduleIds.filter(id => id !== item.id))} />
            <span>{item.title}<small>{item.origin} · <DayTime value={item.startsAt} date={date} /></small></span>
          </label>)}
        </fieldset>}
        {picked.length > scheduleIds.length && <small role="status">현재 목록에서 빠진 일정은 다시 저장할 때 선택이 해제돼요.</small>}
        {data.candidates.length ? <fieldset tabIndex={-1} id="move-options" className="planner-fields reflection-items"><legend>다른 날에 할 일 · {currentSelection.size}개 선택</legend>
          <small>체크한 일의 할 날짜만 바뀌어요. 기한과 약속 시간은 그대로예요.</small>
          {data.candidates.map(task => <label key={task.id} className="today-check"><input type="checkbox" aria-label={task.title} checked={currentSelection.has(task.id)}
              disabled={action.busy || query.checking || (currentSelection.size >= 50 && !currentSelection.has(task.id))} onChange={event => {
                const next = new Map(currentSelection);
                if (event.target.checked) next.set(task.id, task.version);
                else next.delete(task.id);
                setSelected(next);
              }} /><span>{task.title}<small>{task.dueAt ? <>기한 <DayTime value={task.dueAt} date={date} /></> : '기한 없음'}</small></span></label>
          )}
        </fieldset> : <p className="team-meta">다른 날로 옮길 미완료 할 일이 없어요.</p>}
        {(currentSelection.size > 0 || target !== null) && <>
          <label htmlFor="reflection-target">이월 날짜</label>
          <input id="reflection-target" type="date" min={nextDate} max="9999-12-31" required value={targetDate}
            onChange={event => setTarget(event.target.value)} />
          {currentSelection.size > 0 && <p role="status" className="move-summary">
            {data.candidates.filter(t => currentSelection.has(t.id)).map(t => t.title).join(', ')} → {targetDate || '날짜 선택'}
          </p>}
        </>}
        {selectionChanged && <div>
          <p role="status">변경된 할 일이 있어요. 이월할 항목을 다시 골라 주세요.</p>
          <button type="button" className="team-secondary" disabled={query.checking || action.busy}
            onClick={() => setSelected(currentSelection)}>변경된 선택 해제</button>
        </div>}
        <div className="reflection-save">
          {notice && <p role="status">{notice}</p>}
          {action.error != null && <p className="team-error" role="alert">{action.error instanceof TeamApiError && [404, 409].includes(action.error.status)
            ? '일정이나 할 일이 바뀌었어요. 최신 목록에서 다시 골라 주세요.' : teamErrorMessage(action.error)}</p>}

          {currentSelection.size > 0 && <button type="button" className="team-text-button"
            aria-label={'이월 날짜 변경 ' + targetDate} onClick={() => jumpTo('reflection-target')}>
            {targetDate ? targetDate.slice(targetDate.slice(0, 4) === date.slice(0, 4) ? 5 : 0).replaceAll('-', '/') : '날짜'} 변경
          </button>}
          <button className="team-primary" disabled={action.busy || query.checking || !targetDate || targetDate < nextDate || selectionChanged}>
            {currentSelection.size ? '회고 저장하고 ' + currentSelection.size + '개 옮기기' : '회고 저장'}
          </button>
        </div>
      </form> : <p>이 날짜의 회고는 당일 이후 작성할 수 있어요.</p>}
      {!!moved && <div id="moved-tasks" tabIndex={-1} className="move-summary">
        <strong>이월한 할 일 {moved}건</strong>
        {data.reflection?.movedTasks?.map((task, i) => <div key={i}>{task.title} <time dateTime={task.targetDate}>→ {task.targetDate}</time></div>)}
      </div>}
    </>}
  </section>;
}
