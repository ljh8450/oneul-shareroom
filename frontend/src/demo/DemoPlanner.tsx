import { useRef, useState } from 'react';
import { MobileIcon } from '../MobileIcon';
import { isTask, shift, weekday, weekdays, weekStart, type Item, type Plan } from './planner';
import { DayItems, type DayProps } from './Views';

const periods = ['하루', '주간', '월간'] as const;
const details = ['일정표', '통계', '회고'] as const;
type Period = typeof periods[number];
export type Detail = typeof details[number];
type PlannerProps = DayProps & {
  detail: Detail; show: (value: Detail) => void; select: (date: string) => void; review: () => void;
};
const short = (date: string) => Number(date.slice(5, 7)) + '.' + Number(date.slice(8));
const title = (date: string) => short(date).replace('.', '월 ') + '일';

function calendar(plan: Plan, start: string, month: boolean) {
  const last = new Date(start);
  last.setUTCMonth(last.getUTCMonth() + 1, 0);
  const dates = Array.from({ length: month ? last.getUTCDate() : 7 }, (_, i) => shift(start, i)).filter(Boolean);
  const grid = dates.map(date => ({
    date, total: 0, done: 0, count: 0, first: undefined as Item | undefined,
    minutes: plan.minutes[date] ?? 0, routines: plan.routines?.[date] ?? 0, note: plan.reviews[date],
  }));
  const byDate = new Map(grid.map(row => [row.date, row]));
  for (const item of plan.items) {
    const row = byDate.get(item.date);
    if (!row) continue;
    if (isTask(item)) {
      row.total++;
      if (item.done) row.done++;
    } else {
      row.count++;
      if (!row.first || item.time! < row.first.time!) row.first = item;
    }
  }
  return grid;
}

function choices<T extends string>(label: string, values: readonly T[], active: T, pick: (value: T) => void) {
  return <div className="switch" role="group" aria-label={label}>
    {values.map(value => <button key={value} aria-pressed={active === value} onClick={() => pick(value)}>{value}</button>)}
  </div>;
}

export function DemoPlanner(props: PlannerProps) {
  const { day, today, data, edit, select, detail, show, review } = props;
  const [period, setPeriod] = useState<Period>('주간');
  const [expanded, expand] = useState(false);
  const heading = useRef<HTMLHeadingElement>(null);
  const month = period === '월간', week = period === '주간';
  const schedule = detail === '일정표', notes = detail === '회고';
  const previous = shift(day, week ? -7 : -1, month);
  const next = shift(day, week ? 7 : 1, month);
  const unit = month ? '달' : week ? '주' : '날짜';
  const start = month ? day.slice(0, 7) + '-01' : weekStart(day);
  const grid = calendar(data, start, month);
  const days = month || week ? grid : grid.filter(row => row.date === day);
  const label = days[0].date.slice(0, 4) + '년 ' + (month ? Number(day.slice(5, 7)) + '월'
    : week ? short(start) + ' – ' + short(days.at(-1)!.date) : title(day));
  const sum = days.reduce((acc, row) => ({
    done: acc.done + row.done, total: acc.total + row.total, count: acc.count + row.count,
    minutes: acc.minutes + row.minutes, routines: acc.routines + row.routines,
  }), { done: 0, total: 0, count: 0, minutes: 0, routines: 0 });
  const recorded = days.filter(d => d.note != null).reverse();
  const open = days.filter(d => d.total > d.done);
  const target = days.filter(d => d.date <= today && d.date <= day).at(-1);
  const rows = notes ? recorded : days.filter(d => d.total || d.count || d.minutes || d.routines);
  function change(view: Detail) {
    show(view);
    expand(false);
  }
  function pick(date: string) {
    select(date);
    if (schedule && !month) return;
    change('일정표');
    // On short screens keep the selected day and its first task above the bottom menu.
    requestAnimationFrame(() => {
      const node = heading.current;
      const frame = node?.closest('.content');
      if (!frame || !node) return;
      node.focus({ preventScroll: true });
      const rect = node.getBoundingClientRect(), area = frame.getBoundingClientRect();
      if (rect.top < area.top) frame.scrollBy({ top: rect.top - area.top - 80 });
      else if (rect.bottom + 160 > area.bottom) frame.scrollBy({ top: rect.bottom + 160 - area.bottom });
    });
  }
  function write(date: string) {
    select(date);
    review();
  }
  const range = <strong aria-live="polite">{label}</strong>;
  return <div className="planner">
    <section className="block picker" aria-label="일정 탐색">
      <div className="row">
        <h2>일정</h2>
        {choices('조회 기간', periods, period, value => { expand(false); setPeriod(value); })}
      </div>
      <div className="range">
        <button aria-label={'이전 ' + unit} disabled={!previous} onClick={() => select(previous)}>‹</button>
        {schedule ? <label>
          {range}<MobileIcon name="today" />
          <input type="date" min="0001-01-01" max="9999-12-31" aria-label="일정 날짜 선택" value={day}
            onChange={e => { if (e.target.value && e.target.validity.valid) select(e.target.value); }}
            onClick={e => { try { e.currentTarget.showPicker?.(); } catch { /* The native input remains usable. */ } }} />
        </label> : <button aria-expanded={expanded} aria-label={label + (expanded ? ' 달력 접기' : ' 달력 펼치기')}
          onClick={() => expand(!expanded)}>{range}<MobileIcon name="right" /></button>}
        <button aria-label={'다음 ' + unit} disabled={!next} onClick={() => select(next)}>›</button>
        <button className="action" disabled={today === day} onClick={() => select(today)}>오늘</button>
      </div>
      {(schedule || expanded) && <div className="dates" role="group" aria-label={month ? '월간 캘린더' : '주간 날짜'}>
        {weekdays.slice(1).concat('일').map(d => <small key={d} aria-hidden="true">{d}</small>)}
        {grid.map(({ date, done, total, count, first, note }, index) => {
          const description = date + ', 할 일 ' + done + '/' + total + ' 완료' +
            (first ? ', 일정 ' + count + '건 ' + first.title : '') + (note != null ? ', 회고 작성' : '');
          return <button key={date} aria-label={description} title={description}
            aria-current={date === today ? 'date' : undefined} aria-pressed={day === date}
            style={!index ? { gridColumnStart: (weekday(start) + 6) % 7 + 1 } : undefined}
            onClick={() => schedule ? pick(date) : select(date)}>
            {Number(date.slice(8))}
            <span aria-hidden="true">
              {!!total && <i data-done={total === done || undefined} />}
              {!!count && <b>{count}건</b>}
              {note != null && <i className="noted" />}
            </span>
          </button>;
        })}
      </div>}
      <div className="facts" role="group" aria-label={period + ' 요약'}>
        <span>할 일 완료<strong>{sum.done}/{sum.total}</strong></span>
        <span>약속<strong>{sum.count}건</strong></span>
        <span>루틴 완료<strong>{sum.routines}건</strong></span>
        <span>집중<strong>{sum.minutes}분</strong></span>
      </div>
    </section>
    <div>
      {choices('일정 보기', details, detail, change)}
      {schedule ? <>
        <div className="row selected">
          <h3 tabIndex={-1} ref={heading} aria-live="polite">{title(day)} ({weekdays[weekday(day)]})</h3>
          <button className="action solid" aria-label="할 일 추가" onClick={() => edit()}><MobileIcon name="plus" />할 일</button>
          <button className="action" aria-label="개인 약속 추가" onClick={() => edit(undefined, true)}><MobileIcon name="plus" />약속</button>
        </div>
        <DayItems {...props} planner />
      </> : <section className="block report" aria-label={period + ' ' + detail}>
        <div className="row">
          <h3>{period} {detail}</h3>
          {notes && target && <button className="action" onClick={() => write(target.date)}>
            {short(target.date)} 회고 {target.note != null ? '편집' : '쓰기'}
          </button>}
        </div>
        <div className="facts">
          <span>완료율<strong>{sum.total ? Math.round(100 * sum.done / sum.total) + '%' : '–'}</strong></span>
          <span>남은 일<strong>{sum.total - sum.done}건</strong></span>
          <span>기록한 날<strong>{recorded.length}일</strong></span>
        </div>
        {notes && !!open.length && <details>
          <summary>남은 일이 있는 날 {open.length}일</summary>
          {open.map(row => <button className="item" key={row.date} onClick={() => pick(row.date)}>
            <time dateTime={row.date}>{title(row.date)}</time>{row.total - row.done}건 남음<MobileIcon name="right" />
          </button>)}
        </details>}
        <h3>{notes ? '하루 회고' : '날짜별 활동'}</h3>
        {!rows.length && <p>{!notes ? '일정표에서 할 일이나 약속을 추가해 보세요.'
          : target ? '아직 남긴 회고가 없어요.' : '회고는 오늘까지의 날짜에 쓸 수 있어요.'}</p>}
        {rows.map(row => <button className="item" key={row.date} onClick={() => notes ? write(row.date) : pick(row.date)}>
          <time dateTime={row.date}>{short(row.date)}</time>
          <span>{notes ? row.note || '회고 보기' : <>
            완료 {row.done}/{row.total} · 약속 {row.count} · 루틴 {row.routines} · 집중 {row.minutes}분
            {!!row.total && <progress aria-hidden="true" value={row.done} max={row.total} />}
          </>}</span>
          <MobileIcon name="right" />
        </button>)}
      </section>}
    </div>
  </div>;
}
