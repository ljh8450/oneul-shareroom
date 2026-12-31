// Only synthetic data lives here. No imports from the session, push or API modules.
import { team, validExamples, type Examples, type Mode } from './social.ts';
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
export type Variant = Exclude<Mode, '보통'>;
export type Plan = {
  items: Item[];
  reviews: Record<string, string>;
  minutes: Record<string, number>;
  routines?: Record<string, number>;
};
export type Demo = Plan & {
  plans?: Partial<Record<Variant, Plan>>;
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
export function shift(date: string, step: number, month = false) {
  const value = new Date(date);
  if (month) {
    const n = value.getUTCDate();
    value.setUTCMonth(value.getUTCMonth() + step + 1, 0);
    value.setUTCDate(Math.min(n, value.getUTCDate()));
  } else value.setUTCDate(value.getUTCDate() + step);
  return value.getUTCFullYear() >= 1 && value.getUTCFullYear() <= 9999 ? value.toISOString().slice(0, 10) : '';
}
export function weekStart(day: string) {
  return shift(day, -((weekday(day) + 6) % 7));
}
export function weekday(date: string) {
  return new Date(date).getUTCDay();
}
export function label(date: string, name = weekdays[weekday(date)]) {
  const [, month, day] = date.split('-');
  return Number(month) + '월 ' + Number(day) + '일 ' + name + '요일';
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
    minutes: { [day]: 35 }, routines: { [day]: 1 }, reviews: {}, timer: null, added: false, read: false,
  };
}

// Only edits materialize a separate snapshot. The normal plan is shared with Today and Focus.
export function planSample(mode: Variant, today: string): Plan {
  const items: Item[] = [];
  const minutes: Plan['minutes'] = {}, routines: Plan['minutes'] = {}, reviews: Plan['reviews'] = {};
  if (mode === '많음') {
    const tasks = ['발표 자료 검토', '프로토타입 수정', '독서 노트 정리', '사례 조사', '설문 답변 분류', '시장 보기', '운동화 세탁', '여행 일정 짜기'];
    const events = ['동네 산책', '동아리 점심', '도서관 스터디', '요가 수업'];
    for (let i = -30; i <= 30; i++) {
      const date = shift(today, i);
      const index = i + 30;
      for (let j = 0; j < (i ? 2 + index % 4 : tasks.length); j++) {
        items.push({ date, id: date + j, kind: 'task', title: tasks[(index + j) % tasks.length],
          done: i <= 0 && (index + j) % 3 !== 0 });
      }
      events.forEach((title, j) => {
        if (!i || j <= index % 3) items.push({ date, id: date + 'e' + j, kind: 'event', title,
          time: ['08:00', '12:30', '14:00', '19:30'][j] });
      });
      if (i <= 0) {
        minutes[date] = (1 + index % 4) * 25;
        routines[date] = index % 3;
        if (i && index % 2) reviews[date] = index % 4 === 1 ? '산책을 하니 오후에 더 집중할 수 있었다.' : '내일은 가장 중요한 일부터 시작하기.';
      }
    }
  }
  return { items, minutes, routines, reviews };
}

function record(value: unknown) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}
function validPlan(data: Plan) {
  return Array.isArray(data?.items) && data.items.every(item => item && typeof item.id === 'string'
    && typeof item.title === 'string' && ['meeting', 'event', 'task', 'prep'].includes(item.kind)
    && /^\d{4}-\d{2}-\d{2}$/.test(item.date) && shift(item.date, 0) === item.date
    && (isTask(item) || typeof item.time === 'string') && (!item.note || typeof item.note === 'string'))
    && record(data.minutes) && Object.values(data.minutes).every(Number.isFinite)
    && (!data.routines || record(data.routines) && Object.values(data.routines).every(Number.isFinite))
    && record(data.reviews) && Object.values(data.reviews).every(note => typeof note === 'string');
}

export function loadDemo(): Demo {
  try {
    const data: Demo = JSON.parse(sessionStorage.getItem(key) ?? 'null');
    if (validPlan(data) && data.items.some(item => item.kind === 'meeting')
        && (!data.lastSession || typeof data.lastSession.title === 'string')
        && (!data.timer || Number.isFinite(data.timer.end) && Number.isFinite(data.timer.remaining)
          && typeof data.timer.title === 'string')) {
      if (data.plans) {
        for (const mode of ['데이터 없음', '많음'] as const) {
          const plan = data.plans[mode];
          if (plan !== undefined && !validPlan(plan)) delete data.plans[mode];
        }
      }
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
