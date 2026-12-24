import type { Account } from '../../shared/api/session';
import type { Today } from './todayApi';

export type TakeToday = (id: string) => Today | undefined;

// A transient handoff to one page, never retained by the account or shared between navigations.
export function openingDay(account: Account, value: unknown) {
  const day = value as Today;
  if (!day || day.date !== account.today || day.timeZone !== account.timeZone
    || ![day.meetings, day.events, day.tasks, day.unplannedTasks].every(items => Array.isArray(items)
      && items.every(item => typeof item?.id === 'string' && typeof item.title === 'string'))
    || !Number.isSafeInteger(day.progress?.total) || !Number.isSafeInteger(day.progress?.done)
    || day.progress.done < 0 || day.progress.done > day.progress.total
    || (day.unplannedNextCursor != null && typeof day.unplannedNextCursor !== 'string')) {
    throw new Error('Invalid today entry.');
  }
  return { viewer: account.id, day, until: performance.now() + 5000 };
}

export function isTodayStart() {
  return (location.pathname === '/' || location.pathname === '/today') && !location.hash;
}
