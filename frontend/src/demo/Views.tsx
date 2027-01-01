import { useRef, type Touch } from 'react';
import { MobileIcon } from '../MobileIcon';
import reader from '../features/today/reader.svg?raw';
import hills from './hills.svg?raw';
import { duration, isTask, label, shift, weekdays, weekStart, type Demo, type Item, type Plan } from './planner';

// These local illustrations are assigned directly to img.src. Escape the
// fragment delimiter so references in their SVGs stay within the image.
export function svgImage(source: string) {
  return 'data:image/svg+xml;charset=utf-8,' + source.replaceAll('#', '%23');
}

const landscape = svgImage(hills);

export function ClockIcon() {
  return <svg className="mobile-icon" aria-hidden="true" viewBox="0 0 24 24" fill="none"
    stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
    <circle cx="12" cy="14" r="8" /><path d="M10 2h4m-2 0v3m6 3 2-2m-8 4v4l3 2" />
  </svg>;
}

export type DayProps = {
  data: Plan; day: string; today: string; recent?: string;
  edit: (item?: Item, event?: boolean) => void; toggle: (item: Item) => void; openTeam: () => void;
};
type TodayProps = DayProps & {
  data: Demo; select: (date: string) => void; review: () => void; focus: () => void;
};
export function Today(props: TodayProps) {
  const { data, day, today, select, review, focus } = props;
  const swipe = useRef<Touch | null>(null);
  const monday = weekStart(day);
  let total = 0, done = 0;
  const marked = new Set<string>();
  for (const item of data.items) {
    marked.add(item.date);
    if (item.date === day && isTask(item)) {
      total++;
      if (item.done) done++;
    }
  }
  const previous = shift(day, -7), next = shift(day, 7);
  return <>
    <header className="row heading">
      <h2>{day === today ? '오늘' : '하루 계획'}</h2>
      <span>{label(day)}</span>
      {day !== today && <button className="subtle" onClick={() => select(today)}>오늘로</button>}
    </header>
    <div className="week" role="group" aria-label="주간 날짜"
      onTouchStart={e => { swipe.current = e.touches.length === 1 ? e.touches[0] : null; }}
      onTouchCancel={() => { swipe.current = null; }}
      onTouchEnd={e => {
        const start = swipe.current;
        swipe.current = null;
        if (!start) return;
        const dx = e.changedTouches[0].clientX - start.clientX;
        const dy = e.changedTouches[0].clientY - start.clientY;
        const target = dx < 0 ? next : previous;
        if (target && Math.abs(dx) > Math.max(48, 2 * Math.abs(dy))) select(target);
      }}>
      <button aria-label="이전 주" disabled={!previous} className="back" onClick={() => select(previous)}><MobileIcon name="right" /></button>
      {Array.from({ length: 7 }, (_, index) => {
        const date = shift(monday, index);
        if (!date) return <span key={index} />;
        const name = weekdays[(index + 1) % 7];
        return <button key={date} aria-label={label(date, name)} aria-current={day === date ? 'date' : undefined}
          onClick={() => select(date)} className={marked.has(date) ? 'marked' : ''}>
          <small>{name}</small><b>{Number(date.slice(-2))}</b>
        </button>;
      })}
      <button aria-label="다음 주" disabled={!next} onClick={() => select(next)}><MobileIcon name="right" /></button>
    </div>
    <div className="summary">
      <img className="hills" src={landscape} decoding="async" width="240" height="104" alt="" />
      <strong>할 일 <em>{done}</em> / {total} 완료</strong>
      <progress aria-label="할 일 완료" value={done} max={total || 1} />
      {day === today ? <button onClick={focus}><ClockIcon />{data.timer ? '타이머 보기' : '집중 ' + (data.minutes[day] ?? 0) + '분'}<MobileIcon name="right" /></button>
        : <span className="day-total"><ClockIcon />집중 {data.minutes[day] ?? 0}분</span>}
    </div>
    <DayItems {...props} />
    <button className="item review" onClick={review}><MobileIcon name="checkList" />하루 회고
      <small>{data.reviews[day] != null ? '다시 보기' : '남은 일 넘기기'}</small><MobileIcon name="right" /></button>
  </>;
}

export function DayItems({ data, day, today, recent, edit, toggle, openTeam, planner }: DayProps & { planner?: boolean }) {
  const entries = data.items.filter(i => i.date === day);
  const tasks = entries.filter(isTask).sort((a, b) => Number(!!a.done) - Number(!!b.done));
  const events = entries.filter(i => !isTask(i)).sort((a, b) => a.time! < b.time! ? -1 : a.time! > b.time! ? 1 : 0);
  return <>
    <section className="block">
      <div className="row"><h3>할 일 <span>{tasks.length}</span></h3>
        {!planner && <button className="subtle" onClick={() => edit()}><MobileIcon name="plus" />추가</button>}</div>
      {tasks.map(item => <div className="task" key={item.id} data-recent={item.id === recent || undefined}>
        <button role="checkbox" aria-checked={!!item.done} aria-label={item.title} className="check" onClick={() => toggle(item)}>
          <span>{item.done && '✓'}</span>
        </button>
        <button className="item" onClick={() => edit(item)}>
          <span>{item.kind === 'prep' && <small>내 준비</small>}{item.title}</span>
          <MobileIcon name="right" />
        </button>
      </div>)}
      {!tasks.length && <button className="empty" onClick={() => edit()}>첫 할 일을 추가해 보세요.</button>}
    </section>
    <section className="block">
      <h3>{planner ? '약속' : day === today ? '오늘 일정' : '일정'} <span>{events.length}</span></h3>
      {events.map(item => <button className="item event" key={item.id} data-recent={item.id === recent || undefined}
        onClick={() => item.kind === 'meeting' ? openTeam() : edit(item)}>
        <time>{item.time}</time><span className={item.kind}>{item.title}</span>
        {item.kind === 'meeting' && <small>팀</small>}<MobileIcon name="right" />
      </button>)}
      {!events.length && (planner ? <button className="empty" onClick={() => edit(undefined, true)}>첫 약속을 추가해 보세요.</button>
        : <p className="empty">예정된 약속이 없어요.</p>)}
    </section>
  </>;
}

export function clockText(ms: number) {
  const seconds = Math.ceil(ms / 1000);
  return Math.floor(seconds / 60).toString().padStart(2, '0') + ':' + (seconds % 60).toString().padStart(2, '0');
}
type FocusProps = {
  data: Demo; left: number; task?: Item; tasks: Item[]; today: string;
  choose: (id: string) => void; toggle: () => void; finish: () => void; stop: () => void;
};
export function Focus({ data, left, task, tasks, today, choose, toggle, finish, stop }: FocusProps) {
  const timer = data.timer;
  return <>
    <h2>오늘의 집중</h2>
    <section className="block focus">
      {timer ? <strong>{timer.title}</strong> : <label>집중할 일
        <select value={task?.id ?? ''} onChange={e => choose(e.target.value)}>
          <option value="">자유 집중</option>
          {tasks.map(t => <option key={t.id} value={t.id}>{t.title}</option>)}
        </select>
      </label>}
      <div className="dial">
        <svg viewBox="0 0 100 100" aria-hidden="true">
          <circle cx="50" cy="50" r="47" />
          <circle cx="50" cy="50" r="47" pathLength="100" strokeDasharray="100" strokeDashoffset={100 * (1 - left / duration)} />
        </svg>
        <img src={svgImage(reader)} alt="" />
        <b role="timer">{clockText(left)}</b>
        <small>{!timer ? '집중할 시간' : timer.end ? '집중 중' : '일시정지'}</small>
      </div>
      <div className="actions">
        {timer && <button className="secondary" onClick={stop}>그만하기</button>}
        <button className="primary" onClick={toggle}>{!timer ? '집중 시작' : timer.end ? '일시정지' : '계속하기'}</button>
      </div>
      {timer ? <button className="text-link wide" onClick={finish}>25분 후로 건너뛰기 <MobileIcon name="right" /></button> :
        <p>체험에서는 시작 후 25분을 건너뛸 수 있어요.</p>}
    </section>
    <div className="block">
      <div className="row"><b>오늘 누적 집중</b><strong>{data.minutes[today] ?? 0}분</strong></div>
      {data.lastSession?.day === today && <div className="record">
        <span>최근 · {data.lastSession.title}</span><strong>+25분</strong>
      </div>}
    </div>
  </>;
}
