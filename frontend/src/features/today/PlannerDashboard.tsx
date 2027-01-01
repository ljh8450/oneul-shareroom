import { useEffect, useCallback, useState, type ReactNode } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { readTeamJson, teamErrorMessage } from '../../shared/api/http';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import './dashboard.css';

export type Period = 'day' | 'week' | 'month';
type Day = {
  date: string; total: number; done: number; schedules: number; firstTitle: string | null;
  routineCompleted: number; focusSeconds: number; reflection: { note: string | null; updatedAt: string } | null;
};
type Dashboard = { viewer: string; period: 'week' | 'month'; start: string; end: string; days: Day[] };
const periods = { day: '하루', week: '주간', month: '월간' };
const weekdays = ['일', '월', '화', '수', '목', '금', '토'];
const tools = ['할 일', '일정', '내 준비', '루틴', '회고', 'AI 초안', '내 파일'];

function atNoon(day: string) {
  return new Date(day + 'T12:00:00Z');
}
function shift(day: string, n: number, month = false) {
  const value = atNoon(day);
  if (month) {
    const date = value.getUTCDate();
    value.setUTCMonth(value.getUTCMonth() + n + 1, 0);
    value.setUTCDate(Math.min(date, value.getUTCDate()));
  } else {
    value.setUTCDate(value.getUTCDate() + n);
  }
  const year = value.getUTCFullYear();
  return year > 0 && year <= 9999 ? value.toISOString().slice(0, 10) : null;
}
function dayLabel(day: string) {
  return Number(day.slice(5, 7)) + '월 ' + Number(day.slice(8)) + '일';
}
function shortDate(day: string) {
  return Number(day.slice(5, 7)) + '.' + Number(day.slice(8));
}
function duration(seconds: number) {
  if (seconds && seconds < 60) return '1분 미만';
  const minutes = Math.floor(seconds / 60);
  const hours = Math.floor(minutes / 60);
  return hours ? hours + '시간' + (minutes % 60 ? ' ' + minutes % 60 + '분' : '') : minutes + '분';
}

function summarize(days: Day[]) {
  const counts = days.reduce((sum, day) => ({
    total: sum.total + day.total, done: sum.done + day.done, schedules: sum.schedules + day.schedules,
    routines: sum.routines + day.routineCompleted, seconds: sum.seconds + day.focusSeconds,
  }), { total: 0, done: 0, schedules: 0, routines: 0, seconds: 0 });
  return { ...counts, rate: counts.total ? Math.round(100 * counts.done / counts.total) + '%' : '–' };
}

function DateGrid({ dates, records, selected, today, month, onPick }: {
  dates: string[]; records: Day[]; selected: string; today: string; month: boolean; onPick: (day: string) => void;
}) {
  const byDate = new Map(records.map(row => [row.date, row]));
  return <div className="schedule-grid" data-month={month || undefined} role="group" aria-label={month ? '월간 캘린더' : '주간 날짜'}>
    {weekdays.slice(1).concat('일').map(day => <span key={day} aria-hidden="true">{day}</span>)}
    {dates.map((date, i) => {
      const row = byDate.get(date);
      const count = row?.schedules ?? 0;
      const title = row?.firstTitle ?? '';
      const description = date + (row ? ', 할 일 ' + row.done + '/' + row.total + ' 완료' +
        (count ? ', 일정 ' + count + '건 ' + title : '') + (row.reflection ? ', 회고 작성' : '') : '');
      return <button key={date} type="button" aria-label={description} title={description}
        aria-pressed={date === selected} aria-current={date === today ? 'date' : undefined}
        style={!i ? { gridColumnStart: (atNoon(date).getUTCDay() + 6) % 7 + 1 } : undefined}
        onClick={() => onPick(date)}>
        <span>{Number(date.slice(8))}</span>
        <span className="schedule-indicators" aria-hidden="true">
          {!!row?.total && <i data-complete={row.total === row.done || undefined} />}
          {count > 0 && <b>{count}건</b>}
          {!!row?.reflection && <i data-note />}</span>
        {month && title && <small>{title}</small>}
      </button>;
    })}
  </div>;
}

function PeriodDetails({ days, period, review, selected, today, onOpen }: {
  days: Day[]; period: Period; review: boolean; selected: string; today: string;
  onOpen: (date: string, view: string) => void;
}) {
  const sum = summarize(days);
  const notes = days.filter(day => day.reflection).reverse();
  const open = days.filter(day => day.total > day.done);
  const best = days.filter(day => day.done).sort((a, b) => b.done - a.done)[0];
  const title = periods[period] + (review ? ' 회고' : ' 통계');
  const available = days.filter(day => day.date <= today && day.date !== '9999-12-31');
  const target = available.find(day => day.date === selected) ?? available.at(-1);
  const activeDays = days.filter(day => day.total || day.routineCompleted || day.schedules || day.focusSeconds);
  return <section className="team-card schedule-details" aria-label={title}>
    <div className="schedule-detail-heading">
      <h2>{title}</h2>
      {review && target && <button className="team-secondary" type="button" onClick={() => onOpen(target.date, '회고')}>
        {shortDate(target.date)} 회고 {target.reflection ? '편집' : '쓰기'}</button>}
    </div>
    <div className="schedule-facts">
      <span>완료율 <strong>{sum.rate}</strong></span>
      <span>남은 일 <strong>{sum.total - sum.done}건</strong></span>
      <span>기록한 날 <strong>{notes.length}일</strong></span>
    </div>
    <p className="team-meta">할 일은 계획한 날짜 기준이에요. {best &&
      <>{dayLabel(best.date)}에 가장 많이 마쳤어요. ({best.done}건)</>}</p>
    {review ? <>
      {open.length > 0 && <details>
        <summary>남은 일이 있는 날 {open.length}일</summary>
        <div className="schedule-results">
          {open.map(row => <button type="button" key={row.date} onClick={() => onOpen(row.date, '모아보기')}>
            <time dateTime={row.date}>{dayLabel(row.date)}</time><span>{row.total - row.done}건 남음</span><MobileIcon name="right" />
          </button>)}
        </div>
      </details>}
      <h3>하루 회고</h3>
      {!notes.length && <p className="team-meta">{target ? '아직 남긴 기록이 없어요. 날짜를 고르고 회고를 써 보세요.' :
        '회고는 오늘까지의 날짜에 쓸 수 있어요.'}</p>}
      <div className="schedule-results">
        {notes.map(row => <button type="button" key={row.date} onClick={() => onOpen(row.date, '회고')}>
          <time dateTime={row.date}>{dayLabel(row.date)}</time>
          <span>{row.reflection?.note || '회고 보기'}</span><MobileIcon name="right" /></button>)}
      </div>
    </> : <>
      <h3>날짜별 활동</h3>
      {!activeDays.length && <p className="team-meta">아직 활동이 없어요. 일정표에서 할 일이나 약속을 추가해 보세요.</p>}
      <div className="schedule-results">
        {activeDays.map(row => <button type="button" key={row.date} onClick={() => onOpen(row.date, '모아보기')}>
          <time dateTime={row.date}>{shortDate(row.date)}</time>
          <span>완료 {row.done}/{row.total} · 약속 {row.schedules} · 루틴 {row.routineCompleted} · 집중 {duration(row.focusSeconds)}
            {!!row.total && <progress value={row.done} max={row.total} />}</span>
          <MobileIcon name="right" /></button>)}
      </div>
    </>}
  </section>;
}

export type SummaryCache = { key: string; until: number; data: Dashboard };
export function PlannerDashboard({ cache, active, selected, today, accountId, revision, checkSession, view,
  onView, onDate, actions, period, setPeriod }: {
  cache: {current: SummaryCache | null}; active: boolean; selected: string; today: string; accountId: string; revision: number;
  checkSession: () => void; view: string; onView: (view: string) => void; onDate: (date: string | null) => void;
  actions: ReactNode; period: Period; setPeriod: (value: Period) => void;
}) {
  const [expanded, setExpanded] = useState(false);
  const compact = view !== '모아보기';
  const month = period === 'month';
  const step = period === 'week' ? 7 : 1;
  const previous = shift(selected, -step, month);
  const next = shift(selected, step, month);
  const start = month ? selected.slice(0, 7) + '-01' : shift(selected, -((atNoon(selected).getUTCDay() + 6) % 7))!;
  const last = atNoon(start);
  last.setUTCMonth(last.getUTCMonth() + 1, 0);
  const dates = Array.from({ length: month ? last.getUTCDate() : 7 }, (_, i) => shift(start, i)).filter(d => d !== null);
  const end = dates.at(-1)!;
  const span = month ? 'month' : 'week';
  const read = useCallback(async (signal: AbortSignal) => {
    const result = await readTeamJson<Dashboard>('/api/planner/dashboard/' + span + '/' + start, signal, accountId);
    if (result.viewer !== accountId || result.period !== span || result.start !== start || result.end !== end
      || !Array.isArray(result.days) || !result.days.length || result.days.some((row, index) => row.date !== shift(start, index))
      || result.days.at(-1)?.date !== end) {
      throw new Error('다른 계정 또는 기간의 응답이에요.');
    }
    return result;
  }, [span, start, end, accountId]);
  const query = useTeamQuery(read, active, checkSession, false, revision);
  // Scoped to the mounted day editor. Never cache notes, names or credentials.
  const key = JSON.stringify([accountId,span,start,revision,today]);
  const [cached] = useState(() => cache.current);
  const [expired, expire] = useState(false);
  useEffect(() => {
    if (!cached) return;
    const timer = window.setTimeout(() => expire(true), Math.max(0, cached.until - performance.now()));
    return () => clearTimeout(timer);
  }, [cached]);
  const fresh = query.result.kind === 'ready' ? query.result.data : null;
  useEffect(() => {
    if (!active || query.result.kind === 'error') cache.current = null;
    else if (fresh && fresh.viewer === accountId && fresh.start === start && fresh.period === span && !document.hidden) {
      const days = fresh.days.map(row => ({...row,firstTitle:null,reflection:null}));
      cache.current = {key,until:performance.now()+15000,data:{...fresh, days}};
    }
  }, [cache, fresh, active, query.result.kind, key, accountId, start, span]);
  const preview = !fresh && !expired && active && query.result.kind !== 'error' &&
    cached?.key === key && cached === cache.current && cached.until > performance.now();
  const data = fresh ?? (preview ? cached.data : null);
  const records = data && data.viewer === accountId && data.start === start && data.period === span ? data.days : [];
  const days = period === 'day' ? records.filter(row => row.date === selected) : records;
  const sum = summarize(days);
  const review = view === '기간 회고';
  const detail = review || view === '통계';
  const dateTitle = period === 'day' ? dayLabel(selected) : month ? Number(selected.slice(5, 7)) + '월'
    : shortDate(start) + ' – ' + shortDate(end);
  const label = (period === 'day' ? selected : start).slice(0, 4) + '년 ' + dateTitle;
  const unit = month ? '달' : period === 'week' ? '주' : '날짜';
  const choices = [['모아보기', '일정표'], ['통계', '통계'], [period === 'day' ? '회고' : '기간 회고', '회고']];
  const inTools = tools.includes(view) && !choices.some(([id]) => id === view);

  function open(day: string, panel: string) {
    setExpanded(false);
    onView(panel);
    if (day !== selected) onDate(day === today ? null : day);
  }

  function pick(day: string) {
    if (day !== selected) onDate(day === today ? null : day);
    if (!month || detail || !matchMedia('(max-width: 640px)').matches) return;
    // Keep the calendar open. Reveal the selected day and its first row above the bottom tabs.
    requestAnimationFrame(() => {
      const heading = document.getElementById('schedule-selected');
      if (!heading) return;
      const offset = heading.getBoundingClientRect().bottom + 200 - window.innerHeight;
      if (offset > 0) {
        heading.focus({ preventScroll: true });
        window.scrollBy({ top: offset });
      }
    });
  }

  function changePeriod(value: Period) {
    if (value === period) return;
    setExpanded(false);
    setPeriod(value);
    if (view === '회고' || review) onView(value === 'day' ? '회고' : '기간 회고');
    else if (!detail) onView('모아보기');
  }

  return <>
    <section className="schedule-picker team-card" aria-label="일정 탐색">
      <div className="schedule-period">
        <h1>일정</h1>
        <div className="schedule-switch" role="group" aria-label="조회 기간">
          {(Object.keys(periods) as Period[]).map(value => <button key={value} type="button"
            aria-pressed={value === period} onClick={() => changePeriod(value)}>{periods[value]}</button>)}
        </div>
      </div>
      <div className="schedule-range">
        <button type="button" aria-label={'이전 ' + unit} onClick={() => previous && onDate(previous)} disabled={!previous}>‹</button>
        {compact ? <button type="button" className="schedule-toggle" aria-expanded={expanded}
          aria-label={label + (expanded ? ' 달력 접기' : ' 달력 펼치기')} onClick={() => setExpanded(!expanded)}>
          <strong aria-live="polite">{label}</strong><MobileIcon name="right" />
        </button> : <label>
          <strong aria-live="polite">{label}</strong><MobileIcon name="today" />
          <input aria-label="일정 날짜 선택" type="date" min="0001-01-01" max="9999-12-31" value={selected}
            onChange={e => { if (e.target.value && e.target.validity.valid) onDate(e.target.value === today ? null : e.target.value); }} />
        </label>}
        <button type="button" aria-label={'다음 ' + unit} onClick={() => next && onDate(next)} disabled={!next}>›</button>
        <button type="button" onClick={() => onDate(null)} disabled={selected === today}>오늘</button>
      </div>
      {(!compact || expanded) && <>
        <DateGrid dates={dates} records={records} selected={selected} today={today} month={month} onPick={pick} />
        {records.some(day => day.total || day.reflection) && <div className="schedule-key">
          {records.some(day => day.total > day.done) && <span>남은 일</span>}
          {records.some(day => day.total && day.total === day.done) && <span data-complete>모두 완료</span>}
          {records.some(day => day.reflection) && <span data-note>회고</span>}
        </div>}
      </>}
      {preview && <small role="status">최근 요약 · 최신 내용 확인 중</small>}
      {query.result.kind === 'error' ? <div role="alert" className="schedule-error">
        {periods[period]} 요약을 불러오지 못했어요. {teamErrorMessage(query.result.error)}
        <button type="button" className="team-text-button" onClick={query.reload}>요약 다시 불러오기</button>
      </div> : !days.length ? <p role="status">일정 요약을 불러오고 있어요.</p> :
        <div className="schedule-total" role="group" aria-label={periods[period] + ' 요약'}>
          <span>할 일 완료<strong>{sum.done}/{sum.total}</strong></span>
          <span>약속<strong>{sum.schedules}건</strong></span>
          <span>루틴 완료<strong>{sum.routines}건</strong></span>
          <span>집중<strong>{duration(sum.seconds)}</strong></span>
        </div>}
    </section>
    <div className="schedule-controls">
        <div className="schedule-tabs" role="group" aria-label="일정 보기">
          {choices.map(([id, title]) => <button type="button" key={id} aria-pressed={view === id} onClick={() => open(selected, id)}>{title}</button>)}
          <label data-selected={inTools || undefined}>
            {inTools ? view === '회고' ? '하루 회고' : view : '도구'}<MobileIcon name="right" />
            <select aria-label="일정 도구" value={inTools ? view : ''} onChange={event => open(selected, event.target.value)}>
              <option disabled value="">일정 도구</option>
              {tools.map(id => <option key={id} value={id}>{id === '회고' ? '하루 회고' : id === '일정' ? '약속 전체' : id}</option>)}
            </select>
          </label>
        </div>
        {!detail && <div className="schedule-selected">
          <h2 id="schedule-selected" tabIndex={-1} aria-live="polite">{dayLabel(selected)} ({weekdays[atNoon(selected).getUTCDay()]})</h2>
          {(view === '모아보기' || view === '할 일' || view === '일정') ? actions :
            <button className="team-text-button" type="button" onClick={() => onView('모아보기')}>일정표로</button>}
        </div>}
        {!preview && detail && !!days.length && <PeriodDetails days={days} period={period} review={review}
          selected={selected} today={today} onOpen={open} />}
    </div>
  </>;
}
