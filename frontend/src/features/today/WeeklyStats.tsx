import { useCallback } from 'react';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import { getWeek } from './routineApi';

export function WeeklyStats({ date, checkSession, revision }: {
  date: string; checkSession: () => void; revision: number;
}) {
  const read = useCallback((signal: AbortSignal) => getWeek(date, signal), [date]);
  const query = useTeamQuery(read, true, checkSession, true, revision);
  const days = query.result.kind === 'ready' ? query.result.data.days : [];
  const totals = days.reduce((sum, day) => ({
    planned: sum.planned + day.planned, done: sum.done + day.completed,
    routines: sum.routines + day.routineCompleted,
  }), {planned: 0, done: 0, routines: 0});
  const max = Math.max(1, ...days.map(day => day.completed + day.routineCompleted));
  return <section className="team-card weekly-stats" aria-label="나의 주간 통계">
    <h2>주간 완료 기록</h2>
    {query.result.kind === 'error' || (query.result.kind === 'ready' && query.result.refreshFailure)
      ? <p role="alert">통계를 불러오지 못했어요. <button type="button" className="team-text-button" onClick={query.reload}>다시 시도</button></p>
      : !days.length ? <p role="status">통계를 불러오는 중이에요.</p> : <>
        <p className="team-meta">{days[0].date} ~ {days[days.length - 1].date} · 서울</p>
        <dl>
          <div><dt>할 일 계획</dt><dd>{totals.planned}건</dd></div>
          <div><dt>할 일 완료</dt><dd>{totals.done}건</dd></div>
          <div><dt>루틴 완료</dt><dd>{totals.routines}건</dd></div>
        </dl>
        <div className="week-key"><span>할 일</span><span>루틴</span></div>
        <ul>{days.map((day, i) => <li key={day.date}>
          <time dateTime={day.date}>{day.date.slice(5).replace('-', '/')} {'월화수목금토일'[i]}</time>
          <span className="week-track" aria-hidden="true">
            <i style={{ width: 100 * day.completed / max + '%' }} />
            <i style={{ width: 100 * day.routineCompleted / max + '%' }} />
          </span>
          <span role="img" aria-label={'할 일 완료 ' + day.completed + '건, 루틴 완료 ' + day.routineCompleted + '건'}>{day.completed} · {day.routineCompleted}</span>
        </li>)}</ul>
        <p className="team-meta">{!totals.done && !totals.routines && '이 주에는 아직 완료 기록이 없어요. '}
          계획은 할 날짜, 완료는 실제로 마친 날 기준이에요. 위에서 날짜를 바꾸면 다른 주도 볼 수 있어요.</p>
      </>}
  </section>;
}
