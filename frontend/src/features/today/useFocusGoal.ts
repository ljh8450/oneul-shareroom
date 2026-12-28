import { useEffect, useEffectEvent, useRef, useState } from 'react';
import { TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { withTimeout } from '../../shared/api/session';
import type { StudyGoal, StudyMe } from '../study/types';

export type Allocation = StudyGoal['minutes'];
type Goal = Omit<StudyGoal, 'version'>;
type Failure = { message: string; refreshTasks?: boolean };
type Legacy = { raw: string | null; hours: string | null; daily: number; plan?: { date: string; minutes: Allocation } };
type Options = {
  accountId: string;
  snapshot?: StudyMe;
  acceptGoal: (result: StudyMe) => void;
  refresh: () => Promise<void>;
  checkSession?: () => void;
};

const path = '/api/study/goal';
export const validGoal = (value: number) => Number.isInteger(value) && value > 0 && value <= 1440;
export const sumMinutes = (values: Allocation) => Object.values(values).reduce((sum, n) => sum + n, 0);
export const targetMinutes = (value: Goal) => sumMinutes(value.minutes) || value.daily;

function same(a: Goal, b: Goal) {
  return a.daily === b.daily && Object.keys(a.minutes).length === Object.keys(b.minutes).length
    && Object.entries(a.minutes).every(([id, n]) => b.minutes[id] === n);
}

// Only explicit preferences are eligible for import. A brand-new device must never
// win an initial sync by publishing the UI's three-hour default.
function previous(key: string, hourKey: string): Legacy | null {
  try {
    const raw = localStorage.getItem(key);
    const hours = localStorage.getItem(hourKey);
    let stored;
    try { stored = JSON.parse(raw ?? 'null'); } catch { /* Try the older hour setting. */ }
    if (stored?.synced === true) return null;
    if (validGoal(stored?.daily)) {
      const { daily, plan } = stored;
      if (typeof plan?.date === 'string' && plan.minutes && typeof plan.minutes === 'object'
          && !Array.isArray(plan.minutes) && Object.values<number>(plan.minutes).every(validGoal)
          && validGoal(sumMinutes(plan.minutes))) {
        return { raw, hours, daily, plan };
      }
      return { raw, hours, daily };
    }
    if ([2, 3, 4, 5].includes(Number(hours))) return { raw, hours, daily: Number(hours) * 60 };
  } catch { /* Account settings work even without local storage. */ }
  return null;
}

export function useFocusGoal({ accountId, snapshot, acceptGoal, refresh, checkSession }: Options) {
  const key = 'shareroom:focus-goal:' + accountId;
  const hourKey = 'shareroom:goal-hours:' + accountId;
  const marker = 'shareroom:focus-change:' + accountId;
  const [legacy, setLegacy] = useState(() => previous(key, hourKey));
  const [busy, setBusy] = useState(false);
  const [importError, setImportError] = useState('');
  const writing = useRef(false);
  const imported = useRef<Legacy | null>(null);
  const retry = useRef<{ body: string; key: string } | null>(null);
  const mounted = useRef(false);
  const date = snapshot?.date;
  const account = snapshot?.goal;
  const local = legacy && { daily: legacy.daily, minutes: legacy.plan && legacy.plan.date === date ? legacy.plan.minutes : {} };
  const active = !account?.version && local ? local : account ?? { daily: 180, minutes: {} };

  useEffect(() => {
    mounted.current = true;
    function changed(event: StorageEvent) {
      if (event.key === key || event.key === hourKey || event.key === null) {
        setLegacy(previous(key, hourKey));
        setImportError('');
      }
    }
    window.addEventListener('storage', changed);
    return () => { mounted.current = false; window.removeEventListener('storage', changed); };
  }, [key, hourKey]);

  // Retain original values for older app versions. Mark only the exact record the
  // user saw, never a competing tab's more recent edit. Don't cache new plans.
  function resolveLegacy() {
    if (!legacy) return;
    try {
      if (localStorage.getItem(key) !== legacy.raw || localStorage.getItem(hourKey) !== legacy.hours) return;
      localStorage.setItem(key, JSON.stringify({ daily: legacy.daily, plan: legacy.plan, synced: true }));
    } catch { /* No marker means we may offer this choice again. */ }
    setLegacy(null);
    setImportError('');
  }

  async function apply(next: Goal): Promise<Failure | undefined> {
    if (writing.current || !date || !account) return { message: '목표를 다시 확인해 주세요.' };
    if (account.version && same(account, next)) {
      resolveLegacy();
      return;
    }
    writing.current = true;
    setBusy(true);
    const body = JSON.stringify({ expectedVersion: account.version, date, daily: next.daily, minutes: next.minutes });
    const intent = await pendingWrite(accountId, path, body,
      retry.current?.body === body ? retry.current.key : crypto.randomUUID());
    retry.current = { body, key: intent.key };
    try {
      const result: StudyMe = await withTimeout(new AbortController().signal, 15000, async signal =>
        (await write(path, accountId, signal, { method: 'PUT', body, keepalive: true,
          headers: { 'Idempotency-Key': intent.key } })).json());
      intent.complete();
      retry.current = null;
      if (mounted.current) acceptGoal(result);
      else window.dispatchEvent(new Event(marker));
      try { localStorage.setItem(marker, crypto.randomUUID()); } catch { /* Also recheck on focus. */ }
      if (result.date !== date || !same(result.goal, next)) {
        if (mounted.current) await refresh();
        return { message: '계정 목표가 바뀌었어요. 최신 내용을 확인해 주세요.' };
      }
      resolveLegacy();
    } catch (error) {
      if (error instanceof TeamApiError && error.status < 500 && ![408, 429].includes(error.status)) {
        intent.complete();
        retry.current = null;
        if (error.status === 401 && mounted.current) checkSession?.();
        if (error.status === 409) {
          if (mounted.current) await refresh();
          return { message: '목표나 할 일이 바뀌었어요. 확인 후 다시 적용해 주세요.', refreshTasks: true };
        }
        return { message: teamErrorMessage(error) };
      }
      return { message: '저장 결과를 확인하지 못했어요. 연결 후 목표 적용을 다시 눌러 주세요.' };
    } finally {
      writing.current = false;
      if (mounted.current) setBusy(false);
    }
  }

  const migrate = useEffectEvent(async () => {
    if (!legacy || !local || !account || !date || writing.current) return;
    if (account.version) {
      if (same(local, account)) resolveLegacy();
      return;
    }
    if (imported.current === legacy) return;
    imported.current = legacy;
    const error = await apply(local);
    if (mounted.current && error) setImportError(error.message);
  });
  useEffect(() => { void migrate(); }, [legacy, account?.version, date]);

  const conflict = account?.version && local && !same(local, account) ? local : null;
  return { daily: active.daily, allocations: Object.keys(active.minutes).length ? active.minutes : undefined,
    target: targetMinutes(active), version: account?.version, apply, busy, conflict, resolveLegacy,
    importError: account?.version ? '' : importError };
}
