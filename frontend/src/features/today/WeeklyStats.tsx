import { useOpeningPanels } from './openingPanels';
import { useCallback, useState } from 'react';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import { getWeek } from './routineApi';

function offsetWeek(day: string, weeks: number) {
  const next = new Date(day + 'T12:00:00Z');
  next.setUTCDate(next.getUTCDate() + weeks * 7);
  return next.getUTCFullYear() >= 1 && next.getUTCFullYear() <= 9999 ? next.toISOString().slice(0, 10) : null;
}

export function WeeklyStats({ date, checkSession, revision, compact }: {
  date: string; checkSession: () => void; revision: number; compact?: boolean;
}) {
  const [week, setWeek] = useState(date);
  const previous = offsetWeek(week, -1);
  const next = offsetWeek(week, 1);
  const panel = useOpeningPanels();
  const read = useCallback((signal: AbortSignal) => panel('week', signal, () => getWeek(week, signal), week), [week, panel]);
  const query = useTeamQuery(read, true, checkSession, false, revision);
  const days = query.result.kind === 'ready' ? query.result.data.days : [];
  const firstDate = days[0]?.date;
  const lastDate = days.at(-1)?.date;
  const weekLabel = firstDate && lastDate
    ? firstDate.replaceAll('-', '.') + ' – ' + lastDate.slice(firstDate.slice(0, 4) === lastDate.slice(0, 4) ? 5 : 0).replaceAll('-', '.')
    : week;
  const totals = days.reduce((sum, day) => ({
    planned: sum.planned + day.planned, done: sum.done + day.completed,
    routines: sum.routines + day.routineCompleted,
  }), {planned: 0, done: 0, routines: 0});
  const max = Math.max(1, ...days.map(day => day.completed + day.routineCompleted));
  const stats = <section className="team-card weekly-stats" aria-label="나의 주간 통계">
    <div className="today-task-heading">
      <h2>주간 완료 기록</h2>
      {week !== date && <button className="team-text-button" type="button" onClick={() => setWeek(date)}>선택한 주로</button>}
    </div>
    <div className="week-navigation">
      <button className="team-secondary" aria-label="이전 주" type="button" disabled={!previous}
        onClick={() => previous && setWeek(previous)}>‹</button>
      <span aria-live="polite">{weekLabel}</span>
      <button className="team-secondary" aria-label="다음 주" type="button" disabled={!next}
        onClick={() => next && setWeek(next)}>›</button>
    </div>
    {query.result.kind === 'error' || (query.result.kind === 'ready' && query.result.refreshFailure)
      ? <p role="alert">통계를 불러오지 못했어요. <button type="button" className="team-text-button" onClick={query.reload}>다시 시도</button></p>
      : !days.length ? <p role="status">통계를 불러오는 중이에요.</p> : <>
        <dl>
          <div><dt>할 일 계획</dt><dd>{totals.planned}건</dd></div>
          <div><dt>할 일 완료</dt><dd>{totals.done}건</dd></div>
          <div><dt>루틴 완료</dt><dd>{totals.routines}건</dd></div>
        </dl>
        <div className="week-key"><span>할 일</span><span>루틴</span></div>
        <ul>{days.map((day, i) => <li key={day.date} data-selected={day.date === date || undefined}>
          <time dateTime={day.date}>{day.date.slice(5).replace('-', '/')} {'월화수목금토일'[i]}</time>
          <span className="week-track" aria-hidden="true">
            <i style={{ width: 100 * day.completed / max + '%' }} />
            <i style={{ width: 100 * day.routineCompleted / max + '%' }} />
          </span>
          <span className="week-values" role="img" aria-label={'할 일 완료 ' + day.completed + '건, 루틴 완료 ' + day.routineCompleted + '건'}><b>{day.completed}</b><b>{day.routineCompleted}</b></span>
        </li>)}</ul>
        <p className="team-meta">{!totals.done && !totals.routines && '이 주에는 아직 완료 기록이 없어요. '}
          서울 기준으로 계획은 할 날짜, 완료는 실제로 마친 날에 집계해요.</p>
      </>}
  </section>;
  return compact ? <details className="schedule-week">
    <summary>완료일 기준 주간 기록</summary>
    {stats}
  </details> : stats;
}
