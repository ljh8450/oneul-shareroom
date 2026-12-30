// Only synthetic data lives here. No imports from the session, push or API modules.
import { team, validExamples, type Examples } from './social.ts';
export { team };
export type Item = {
  id: string;
  kind: 'task' | 'event' | 'meeting' | 'prep';
  title: string;
  date: string;
  time?: string;
  note?: string;
  done?: boolean;
};
export type Timer = { task: string; title: string; end: number; remaining: number };
export type Demo = {
  items: Item[];
  reviews: Record<string, string>;
  minutes: Record<string, number>;
  timer: Timer | null;
  added: boolean;
  lastSession?: { title: string; day: string };
  read: boolean;
  examples?: Examples;
};
export const key = 'oneul.mobile-demo.v1';
export const duration = 25 * 60 * 1000;
export const preparation = '좋은 앱 화면 2장 고르기';
export const weekdays = ['일', '월', '화', '수', '목', '금', '토'];

export function seoulDay(now = Date.now()) {
  return new Date(now + 9 * 3600000).toISOString().slice(0, 10);
}
export function shift(date: string, days: number) {
  return new Date(Date.parse(date) + days * 86400000).toISOString().slice(0, 10);
}
export function weekday(date: string) {
  return new Date(date).getUTCDay();
}
export function label(date: string) {
  const [, month, day] = date.split('-');
  return Number(month) + '월 ' + Number(day) + '일 ' + weekdays[weekday(date)] + '요일';
}
export function isTask(item: Item) {
  return item.kind === 'task' || item.kind === 'prep';
}

export function sample(day: string): Demo {
  return {
    items: [
      { id: '1', kind: 'task', title: '인터뷰 질문 정리하기', date: day, note: '첫 화면에서 어떤 기능부터 찾는지 물어보기' },
      { id: '2', kind: 'task', title: '홈 화면 스케치하기', date: day },
      { id: '3', kind: 'task', title: '아침 독서 10쪽', date: day, done: true },
      { id: '4', kind: 'event', title: '지우와 점심 약속', date: day, time: '12:30', note: '학교 앞 파스타 집' },
      { id: 'meeting', kind: 'meeting', title: team, date: day, time: '20:00' },
      { id: '5', kind: 'task', title: '스터디 피드백 반영하기', date: shift(day, 1) },
      { id: '6', kind: 'event', title: '도서관 책 반납', date: shift(day, 2), time: '14:00' },
      { id: '7', kind: 'task', title: '레퍼런스 모으기', date: shift(day, -1), done: true },
    ],
    minutes: { [day]: 35 }, reviews: {}, timer: null, added: false, read: false,
  };
}

export function loadDemo(): Demo {
  try {
    const data: Demo = JSON.parse(sessionStorage.getItem(key) ?? 'null');
    if (data && data.items.some(item => item.kind === 'meeting') && data.minutes && data.reviews
        && data.items.every(item => typeof item.id === 'string' && typeof item.title === 'string'
          && ['meeting', 'event', 'task', 'prep'].includes(item.kind)
          && /^\d{4}-\d{2}-\d{2}$/.test(item.date) && Number.isFinite(Date.parse(item.date))
          && (isTask(item) || typeof item.time === 'string') && (!item.note || typeof item.note === 'string'))
        && (!data.lastSession || typeof data.lastSession.title === 'string')
        && (!data.timer || Number.isFinite(data.timer.end) && Number.isFinite(data.timer.remaining)
          && typeof data.timer.title === 'string') && Object.values(data.minutes).every(Number.isFinite)
        && Object.values(data.reviews).every(note => typeof note === 'string')) {
      if (!validExamples(data.examples)) delete data.examples;
      return data;
    }
  } catch { /* Private browsing or an unreadable demo snapshot. */ }
  return sample(seoulDay());
}

export function takePreparation<T extends Demo>(data: T, today: string): T {
  if (data.items.some(item => item.kind === 'prep')) return data;
  return { ...data, read: true, items: [
    { id: 'prep', title: preparation, date: today, kind: 'prep' }, ...data.items,
  ] };
}

// The deadline survives background throttling, tab switches and reloads.
export function remaining(timer: Timer | null, now: number) {
  if (!timer) return duration;
  return timer.end ? Math.max(0, timer.end - now) : timer.remaining;
}
export function finish<T extends Demo>(data: T, day: string): T {
  if (!data.timer) return data;
  return { ...data, timer: null, lastSession: { day, title: data.timer.title }, minutes: {
    ...data.minutes, [day]: (data.minutes[day] ?? 0) + duration / 60000,
  } };
}
