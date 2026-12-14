import { useCallback } from 'react';
import { readTeamJson, teamErrorMessage } from '../../shared/api/http';
import { useTeamQuery } from '../../shared/api/useTeamRequests';

type CalendarDay = { date: string; count: number; firstTitle: string };
const weekdays = ['일', '월', '화', '수', '목', '금', '토'];

export function PlannerCalendar({ selected, today, revision, chooseDay, browseMonth, checkSession }: {
  selected: string; today: string; revision: number; chooseDay: (date: string) => void;
  browseMonth: (date: string) => void; checkSession: () => void;
}) {
  const month = selected.slice(0, 7);
  const read = useCallback((signal: AbortSignal) =>
    readTeamJson<CalendarDay[]>('/api/planner/months/' + month, signal), [month]);
  const query = useTeamQuery(read, true, checkSession, false, revision);
  const first = new Date(month + '-01T12:00:00Z');
  const last = new Date(first);
  last.setUTCMonth(first.getUTCMonth() + 1, 0);
  const days = Array.from({ length: last.getUTCDate() }, (_, index) => index + 1);
  const entries = new Map(query.result.kind === 'ready' ? query.result.data.map(day => [day.date, day]) : []);

  function changeMonth(amount: number) {
    const next = new Date(first);
    next.setUTCMonth(first.getUTCMonth() + amount);
    browseMonth(next.toISOString().slice(0, 10));
  }

  return <section className="team-card planner-calendar" aria-label="월간 캘린더">
    <header>
      <h2 id="planner-calendar-month" tabIndex={-1}>{first.getUTCFullYear()}년 {first.getUTCMonth() + 1}월</h2>
      <div className="team-actions">
        <button type="button" className="team-secondary" aria-label="이전 달" disabled={month === '0001-01'} onClick={() => changeMonth(-1)}>‹</button>
        <button type="button" className="team-secondary" aria-label="다음 달" disabled={month === '9999-12'} onClick={() => changeMonth(1)}>›</button>
      </div>
    </header>
    {query.result.kind === 'error' && <p role="alert">{teamErrorMessage(query.result.error)} <button type="button" onClick={query.reload}>달력 다시 불러오기</button></p>}
    {query.result.kind === 'loading' && <p role="status">이번 달 일정을 불러오고 있어요.</p>}
    <div className="calendar-grid">
      {weekdays.map(day => <span className="calendar-weekday" key={day} aria-hidden="true">{day}</span>)}
      {days.map(day => {
        const date = month + '-' + String(day).padStart(2, '0');
        const event = entries.get(date);
        return <button key={date} type="button" className="calendar-day" aria-pressed={date === selected}
          aria-current={date === today ? 'date' : undefined}
          aria-label={date + (event ? ', 일정 ' + event.count + '개, ' + event.firstTitle : '')}
          style={day === 1 ? { gridColumnStart: first.getUTCDay() + 1 } : undefined} onClick={() => chooseDay(date)}>
          <span>{day}</span>
          {event && <><small className="day-count">{event.count}건</small><small>{event.firstTitle}</small>{event.count > 1 && <small>+{event.count - 1}</small>}</>}
        </button>;
      })}
    </div>
  </section>;
}
