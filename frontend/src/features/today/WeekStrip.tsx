import { useRef, type Touch } from 'react';
import { MobileIcon } from '../../MobileIcon';
import './weekStrip.css';

const weekdays = ['월', '화', '수', '목', '금', '토', '일'];
const firstDay = Date.parse('0001-01-01');
const lastDay = Date.parse('9999-12-31');
const day = 86_400_000;
const week = 7 * day;

export function WeekStrip({ date, onChange, disabled }: {
  date: string; onChange: (date: string) => void; disabled: boolean;
}) {
  const swipe = useRef<Touch | null>(null);
  // The server supplies a Seoul calendar day. Work in UTC so device time zones and DST cannot shift it.
  const selected = Date.parse(date);
  if (!(selected >= firstDay && selected <= lastDay)) return null;
  const monday = selected - ((new Date(selected).getUTCDay() + 6) % 7) * day;
  const previous = monday > firstDay ? selected - week : null;
  // The last supported week ends on Friday, even when starting from a weekend.
  const next = monday + week <= lastDay ? Math.min(selected + week, lastDay) : null;

  function choose(target: number | null) {
    if (!disabled && target !== null && target !== selected) {
      onChange(new Date(target).toISOString().slice(0, 10));
    }
  }

  return <div className="planner-week-strip" role="group" aria-label="주간 날짜"
    onKeyDown={event => {
      if (event.altKey || event.ctrlKey || event.metaKey) return;
      if (event.key !== 'ArrowRight' && event.key !== 'ArrowLeft') return;
      const buttons = Array.from(event.currentTarget.querySelectorAll<HTMLButtonElement>('button:enabled'));
      const index = buttons.findIndex(button => button === event.target);
      if (index < 0) return;
      event.preventDefault();
      buttons[index + (event.key === 'ArrowRight' ? 1 : -1)]?.focus();
    }}
    onTouchStart={event => {
      swipe.current = !disabled && event.touches.length === 1 ? event.touches[0] : null;
    }}
    onTouchCancel={() => { swipe.current = null; }}
    onTouchEnd={event => {
      const start = swipe.current;
      swipe.current = null;
      const end = event.changedTouches[0];
      if (!start || event.touches.length || start.identifier !== end.identifier) return;
      const dx = end.clientX - start.clientX;
      const dy = end.clientY - start.clientY;
      if (Math.abs(dx) > Math.max(48, 2 * Math.abs(dy))) choose(dx < 0 ? next : previous);
    }}>
    <button type="button" aria-label="한 주 전으로 이동" disabled={disabled || previous === null}
      onClick={() => choose(previous)}><MobileIcon name="right" /></button>
    {weekdays.map((name, index) => {
      const value = monday + index * day;
      if (value > lastDay) return <span key={name} aria-hidden="true" />;
      const current = new Date(value);
      const label = current.getUTCFullYear() + '년 ' + (current.getUTCMonth() + 1) + '월 ' + current.getUTCDate() + '일 ' + name + '요일';
      return <button type="button" key={name} aria-label={label} aria-pressed={value === selected}
        disabled={disabled} onClick={() => choose(value)}>
        <span>{name}</span>
        <time dateTime={current.toISOString().slice(0, 10)}>{current.getUTCDate()}</time>
      </button>;
    })}
    <button type="button" aria-label="한 주 뒤로 이동" disabled={disabled || next === null}
      onClick={() => choose(next)}><MobileIcon name="right" /></button>
  </div>;
}
