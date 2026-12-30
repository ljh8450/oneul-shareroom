import { useRef, type Touch } from 'react';
import { MobileIcon } from '../MobileIcon';
import reader from '../features/today/reader.svg?inline';
import { Hills } from './Hills';
import { duration, isTask, label, preparation, shift, team, weekday, weekdays, type Demo, type Item } from './planner';

export function ClockIcon() {
  return <svg className="mobile-icon" aria-hidden="true" viewBox="0 0 24 24" fill="none"
    stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
    <circle cx="12" cy="14" r="8" /><path d="M10 2h4m-2 0v3m6 3 2-2m-8 4v4l3 2" />
  </svg>;
}

type TodayProps = {
  data: Demo; day: string; today: string; select: (date: string) => void; recent?: string;
  edit: (item?: Item) => void; toggle: (item: Item) => void;
  review: () => void; focus: () => void; openTeam: () => void;
};
export function Today({ data, day, today, select, recent, edit, toggle, review, focus, openTeam }: TodayProps) {
  const swipe = useRef<Touch | null>(null);
  const monday = shift(day, -((weekday(day) + 6) % 7));
  const entries = data.items.filter(i => i.date === day);
  const tasks = entries.filter(isTask).sort((a, b) => Number(!!a.done) - Number(!!b.done));
  const events = entries.filter(i => !isTask(i)).sort((a, b) => a.time!.localeCompare(b.time!));
  const done = tasks.filter(i => i.done).length;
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
        if (Math.abs(dx) > Math.max(48, 2 * Math.abs(dy))) select(shift(day, dx < 0 ? 7 : -7));
      }}>
      <button aria-label="이전 주" className="back" onClick={() => select(shift(day, -7))}><MobileIcon name="right" /></button>
      {Array.from({ length: 7 }, (_, index) => {
        const date = shift(monday, index);
        return <button key={date} aria-label={label(date)} aria-current={day === date ? 'date' : undefined}
          onClick={() => select(date)} className={data.items.some(i => i.date === date) ? 'marked' : ''}>
          <small>{weekdays[weekday(date)]}</small><b>{Number(date.slice(-2))}</b>
        </button>;
      })}
      <button aria-label="다음 주" onClick={() => select(shift(day, 7))}><MobileIcon name="right" /></button>
    </div>
    <div className="summary">
      <Hills />
      <strong>할 일 <em>{done}</em> / {tasks.length} 완료</strong>
      <progress aria-label="할 일 완료" value={done} max={tasks.length || 1} />
      {day === today ? <button onClick={focus}><ClockIcon />{data.timer ? '타이머 보기' : '집중 ' + (data.minutes[day] ?? 0) + '분'}<MobileIcon name="right" /></button>
        : <span className="day-total"><ClockIcon />집중 {data.minutes[day] ?? 0}분</span>}
    </div>
    <section className="block">
      <div className="row"><h3>할 일 <span>{tasks.length}</span></h3>
        <button className="subtle" onClick={() => edit()}><MobileIcon name="plus" />추가</button></div>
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
      <h3>{day === today ? '오늘 일정' : '일정'} <span>{events.length}</span></h3>
      {events.map(item => <button className="item event" key={item.id} data-recent={item.id === recent || undefined}
        onClick={() => item.kind === 'meeting' ? openTeam() : edit(item)}>
        <time>{item.time}</time><span className={item.kind}>{item.title}</span>
        {item.kind === 'meeting' && <small>팀</small>}<MobileIcon name="right" />
      </button>)}
      {!events.length && <p className="empty">예정된 약속이 없어요.</p>}
    </section>
    <button className="item review" onClick={review}><MobileIcon name="checkList" />하루 회고
      <small>{data.reviews[day] ? '다시 보기' : '남은 일 넘기기'}</small><MobileIcon name="right" /></button>
  </>;
}

export function Team({ meeting, taken, take }: { meeting: Item; taken?: Item; take: () => void }) {
  return <>
    <h2>팀</h2>
    <div className="team-head">
      <small>스터디 · 3명</small>
      <h3>{team}</h3>
      <div className="people"><b>하</b><b>지</b><b>윤</b>하루(나) · 지우 · 윤서</div>
    </div>
    <section className="block">
      <small>제7회 모임</small>
      <h3>한 손으로 쓰기 편한 앱</h3>
      <p className="when"><MobileIcon name="today" />{label(meeting.date)} · {meeting.time}</p>
      <p>자주 쓰는 앱에서 엄지로 누르기 편한 버튼을 찾아보고 각자 고른 화면을 소개해요.</p>
    </section>
    <section className="block">
      <h3>내가 맡은 준비</h3>
      <p><b>{preparation}</b></p>
      <p>내 오늘에 담으면 개인 메모를 남기고 완료 표시를 할 수 있어요.</p>
      <button className="primary wide" onClick={take}>{taken ? '담은 준비 보기' : '내 오늘에 담기'}<MobileIcon name="right" /></button>
    </section>
  </>;
}

export function Inbox({ read, open }: { read: boolean; open: () => void }) {
  return <>
    <h2>알림함</h2>
    <p>예시 알림을 눌러 해당 모임으로 이동해 보세요.</p>
    <button className="item notification" onClick={open}>
      <MobileIcon name="team" />
      <span><strong>{team}</strong>{read ? null : <small>새 알림</small>}<br />다음 모임에서 맡은 준비가 있어요.</span>
      <MobileIcon name="right" />
    </button>
    <small>체험 중에는 기기 알림을 보내지 않아요.</small>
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
        <img src={reader} alt="" />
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
