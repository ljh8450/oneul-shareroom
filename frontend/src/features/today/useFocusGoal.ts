import { useEffect, useState } from 'react';

export type Allocation = Record<string, number>;
type Goal = { daily: number; plan?: { date: string; minutes: Allocation } };
type Saved = { goal: Goal; raw: string | null; temporary?: boolean };

export const validGoal = (value: number) => Number.isInteger(value) && value > 0 && value <= 1440;
export const sumMinutes = (values: Allocation) => Object.values(values).reduce((sum, n) => sum + n, 0);

function loadGoal(key: string, accountId: string): Saved {
  let raw = null;
  let daily = 180;
  try {
    raw = localStorage.getItem(key);
    const hours = Number(localStorage.getItem('shareroom:goal-hours:' + accountId));
    if ([2, 3, 4, 5].includes(hours)) daily = hours * 60;
    const stored = JSON.parse(raw ?? 'null');
    if (validGoal(stored?.daily)) {
      daily = stored.daily;
      const plan = stored.plan;
      if (typeof plan?.date === 'string' && plan.minutes && typeof plan.minutes === 'object'
          && !Array.isArray(plan.minutes) && Object.values<number>(plan.minutes).every(validGoal)
          && validGoal(sumMinutes(plan.minutes))) {
        return { raw, goal: { daily, plan } };
      }
    }
  } catch { /* Keep the previous preference if a browser rejects storage or a record is damaged. */ }
  return { raw, goal: { daily } };
}

// Keep just one day's allocation per account. No descriptions, names or AI input are stored.
export function useFocusGoal(accountId: string, date: string | undefined) {
  const key = 'shareroom:focus-goal:' + accountId;
  const [saved, setSaved] = useState(() => loadGoal(key, accountId));
  useEffect(() => {
    function changed(event: StorageEvent) {
      if (event.key === key || event.key === null) setSaved(loadGoal(key, accountId));
    }
    window.addEventListener('storage', changed);
    return () => window.removeEventListener('storage', changed);
  }, [accountId, key]);
  const { daily, plan } = saved.goal;
  const allocations = plan && plan.date === date ? plan.minutes : undefined;

  function apply(next: number | Allocation) {
    if (!date) return false;
    const current = loadGoal(key, accountId);
    if (current.raw !== saved.raw) {
      setSaved(current);
      return false;
    }
    const goal = typeof next === 'number' ? { daily: next } : { daily, plan: { date, minutes: next } };
    const raw = JSON.stringify(goal);
    try {
      localStorage.setItem(key, raw);
      setSaved({ goal, raw });
    } catch {
      setSaved({ goal, raw: saved.raw, temporary: true });
    }
    return true;
  }
  return { daily, allocations, target: allocations ? sumMinutes(allocations) : daily, saved, apply };
}
