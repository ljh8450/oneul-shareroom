import { useContext, useEffect, useEffectEvent, useRef, useState } from 'react';
import { readTeamJson, TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { withTimeout } from '../../shared/api/session';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { WorkspaceRefresh } from '../../shared/api/useTeamRequests';
import type { StudyMe } from '../study/types';

const path = '/api/study/timer';
const minute = 60_000;
export const maxMinutes = 180;
export function validMinutes(value: number) {
  return Number.isInteger(value) && value >= 1 && value <= maxMinutes;
}

type Action = { action: 'START'; minutes: number; taskId?: string } | { action: 'PAUSE' | 'RESUME' | 'STOP'; sessionId: string };
type Retry = { command: Action; intent: Awaited<ReturnType<typeof pendingWrite>> };
type Clock = { id: string | null; minutes: number; end: number | null; pausedAt: number };
type Options = {
  accountId: string;
  checkSession?: () => void;
  study?: StudyMe;
  onStudyChange?: (me: StudyMe) => void;
};

function readNumber(key: string) {
  try { return Number(localStorage.getItem(key)); } catch { return 0; }
}

function preference(key: string) {
  const value = readNumber(key);
  return validMinutes(value) ? value : 25;
}

// A timer running before the upgrade stays on this device until it finishes.
// Never send its timestamps to the server or backfill a friend's dashboard.
function legacy(key: string, minutes: number): Clock | null {
  const end = readNumber(key);
  return Number.isSafeInteger(end) && end > Date.now() && end <= Date.now() + maxMinutes * minute
    ? { id: null, minutes, end, pausedAt: 0 } : null;
}

function countdown(session: StudyMe['session']): Clock | null {
  if (!session) return null;
  const { id, minutes, paused, remainingSeconds } = session;
  return { id, minutes, end: paused ? null : Date.now() + remainingSeconds * 1000, pausedAt: remainingSeconds };
}

// A read may confirm the write even after its response was lost. Don't keep a
// retry for an operation that no longer applies to this session.
function applicable(command: Action, session: StudyMe['session']) {
  if (command.action === 'START') return !session;
  if (!session || session.id !== command.sessionId) return false;
  return command.action === 'STOP' || (command.action === 'RESUME') === session.paused;
}

export function useFocus({ accountId, checkSession, study, onStudyChange }: Options) {
  const setting = 'shareroom:focus-minutes:' + accountId;
  const previous = 'shareroom:focus-end:' + accountId;
  const marker = 'shareroom:focus-change:' + accountId;
  const section = useRef<HTMLElement>(null);
  const [minutes, setMinutes] = useState(() => preference(setting));
  const [clock, setClock] = useState(() => countdown(study?.session ?? null) ?? legacy(previous, minutes));
  const [now, setNow] = useState(Date.now);
  const [snapshot, setSnapshot] = useState<StudyMe | undefined>(study);
  const [notice, setNotice] = useState('');
  const [finished, setFinished] = useState(false);
  const [busy, setBusy] = useState(false);
  const [pending, setPending] = useState<Retry | null>(null);
  const [ready, setReady] = useState(!!study || clock?.id === null);
  const [readFailed, setReadFailed] = useState(false);
  const read = useRef<AbortController | null>(null);
  const writing = useRef(false);
  const [reread, setReread] = useState(false);
  const mounted = useRef(false);
  const newest = useRef(0);
  const { workspaceRevision } = useContext(WorkspaceRefresh);
  const seconds = !clock ? (finished ? 0 : minutes * 60) : clock.end === null
    ? clock.pausedAt : Math.ceil(Math.max(0, clock.end - now) / 1000);

  function clearLegacy() {
    try { localStorage.removeItem(previous); } catch { /* Server state is authoritative. */ }
  }

  function update(me: StudyMe, publish: boolean) {
    const at = Date.parse(me.now);
    if (!Number.isFinite(at) || !Array.isArray(me.week) || me.week.length !== 7) {
      setReadFailed(true);
      return;
    }
    if (at < newest.current) return;
    newest.current = at;
    // A timer or friends read can have started before a goal write on another connection.
    setSnapshot(current => current?.date === me.date && current.goal?.version > me.goal?.version
      ? { ...me, goal: current.goal } : me);
    setReady(true);
    setReadFailed(false);
    if (pending && !applicable(pending.command, me.session)) {
      pending.intent.complete();
      setPending(null);
    }
    if (me.session) {
      clearLegacy();
      setFinished(false);
    }
    const next = countdown(me.session);
    setNow(Date.now());
    setClock(current => next ?? (current?.id === null ? current : null));
    if (publish) onStudyChange?.(me);
  }

  async function refresh() {
    if (writing.current) { setReread(true); return; }
    read.current?.abort();
    const controller = read.current = new AbortController();
    try {
      const me = await withTimeout(controller.signal, 12_000,
        signal => readTeamJson<StudyMe>('/api/study/me', signal, accountId));
      if (!controller.signal.aborted) update(me, true);
    } catch (error) {
      if (controller.signal.aborted) return;
      if (error instanceof TeamApiError && error.status === 401) checkSession?.();
      else setReadFailed(true);
    } finally {
      if (read.current === controller) read.current = null;
    }
  }

  // Goal-only changes must never rewind a running clock or overwrite a newer board.
  function acceptGoal(me: StudyMe) {
    setSnapshot(current => current?.date === me.date && me.goal.version >= current.goal.version
      ? { ...current, goal: me.goal } : current);
  }

  // The live friends view already contains the account's own clock. On Today,
  // revalidate only when the timer is actually shown or was already running.
  const reconcile = useEffectEvent(refresh);
  const receive = useEffectEvent((me: StudyMe) => {
    if (writing.current) setReread(true);
    else update(me, false);
  });
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; read.current?.abort(); };
  }, []);
  useEffect(() => { if (study) receive(study); }, [study]);
  // A reconnect or a peer can race a lost write response. Reconcile after the
  // retry state has committed, so a successful read can clear that exact intent.
  useEffect(() => {
    if (busy || !reread) return;
    setReread(false);
    void reconcile();
  }, [busy, reread]);
  const inStudy = !!study;
  useEffect(() => {
    if (inStudy || !snapshot) return;
    const midnight = Date.parse(snapshot.date + 'T00:00:00+09:00') + 86400000;
    const timeout = window.setTimeout(() => {
      if (!document.hidden) void reconcile();
    }, Math.max(1000, midnight - Date.parse(snapshot.now) + 250));
    function show() {
      if (!document.hidden && section.current?.getClientRects().length && !read.current) void reconcile();
    }
    document.addEventListener('visibilitychange', show);
    window.addEventListener('focus', show);
    return () => {
      window.clearTimeout(timeout);
      document.removeEventListener('visibilitychange', show);
      window.removeEventListener('focus', show);
    };
  }, [inStudy, snapshot]);
  useEffect(() => {
    if (inStudy) return;
    const target = section.current;
    if (!target || !window.IntersectionObserver || readNumber(previous) > Date.now()) {
      void reconcile();
      return;
    }
    const observer = new IntersectionObserver(([entry]) => {
      if (entry.isIntersecting && !document.hidden) {
        observer.disconnect();
        void reconcile();
      }
    });
    observer.observe(target);
    return () => observer.disconnect();
  }, [inStudy, previous, workspaceRevision]);

  useEffect(() => {
    function sync(event: StorageEvent) {
      if (event.key === setting || event.key === null) setMinutes(preference(setting));
      if (event.key === previous || event.key === null)
        setClock(current => current?.id ? current : legacy(previous, preference(setting)));
      if (event.key === marker && !document.hidden) void reconcile();
    }
    const changed = () => { void reconcile(); };
    window.addEventListener('storage', sync);
    window.addEventListener(marker, changed);
    window.addEventListener('online', changed);
    return () => {
      window.removeEventListener('storage', sync);
      window.removeEventListener(marker, changed);
      window.removeEventListener('online', changed);
    };
  }, [marker, previous, setting]);

  useEffect(() => {
    if (!clock?.end) return;
    const end = clock.end;
    function tick() {
      const at = Date.now();
      setNow(value => Math.ceil((end - value) / 1000) === Math.ceil((end - at) / 1000) ? value : at);
    }
    const id = window.setInterval(tick, 250);
    document.addEventListener('visibilitychange', tick);
    return () => {
      window.clearInterval(id);
      document.removeEventListener('visibilitychange', tick);
    };
  }, [clock?.end]);
  useEffect(() => {
    if (!clock?.end || seconds > 0 || busy) return;
    setClock(null);
    setFinished(true);
    if (clock.id) void reconcile(); // Completion is capped at the deadline by the server.
    else clearLegacy();
  }, [clock, seconds, busy]);

  function configure(value: number) {
    if (clock || !validMinutes(value)) return;
    setMinutes(value);
    setFinished(false);
    setNotice('');
    try { localStorage.setItem(setting, String(value)); }
    catch { setNotice('시간 설정은 이 탭에서만 유지돼요.'); }
  }

  async function submit(command: Action, retry?: Retry['intent']) {
    if (writing.current) return;
    writing.current = true;
    read.current?.abort();
    setBusy(true);
    setNotice('');
    const body = JSON.stringify(command);
    const intent = retry ?? await pendingWrite(accountId, path, body, crypto.randomUUID());
    let conflict = false;
    try {
      // Finishing the write across a page switch avoids losing an acknowledged
      // start. The expected account header still protects a changed login.
      const me: StudyMe = await withTimeout(new AbortController().signal, 15_000, async signal =>
        (await write(path, accountId, signal, { method: 'POST', body, keepalive: true,
          headers: { 'Idempotency-Key': intent.key } })).json());
      intent.complete();
      try { localStorage.setItem(marker, crypto.randomUUID()); } catch { /* Recheck on visibility. */ }
      if (!mounted.current) { window.dispatchEvent(new Event(marker)); return; }
      setPending(null);
      setFinished(false);
      update(me, true);
      if (command.action === 'STOP') setNotice('집중한 시간을 기록했어요.');
      if (command.action === 'START' && !me.session) setNotice('이전 집중이 끝났어요. 새로 시작해 주세요.');
    } catch (error) {
      if (!mounted.current) return;
      if (error instanceof TeamApiError && error.status < 500 && ![408,429].includes(error.status)) {
        intent.complete();
        setPending(null);
        if (error.status === 401) checkSession?.();
        else {
          conflict = error.status === 409 || error.status === 404;
          setNotice(command.action === 'START' && command.taskId && error.status === 404
            ? '오늘 목록에서 사라진 할 일이에요. 연결을 바꾸거나 해제해 주세요.'
            : conflict ? '타이머가 변경됐어요. 최신 상태를 확인해 주세요.' : teamErrorMessage(error));
        }
      } else {
        setPending({ command, intent });
      }
    } finally {
      writing.current = false;
      if (mounted.current) {
        setBusy(false);
        if (conflict) setReread(true);
      }
    }
  }

  function start(taskId?: string) {
    if (ready && !clock && !pending) void submit({ action: 'START', minutes, ...(taskId ? { taskId } : {}) });
  }
  function transition(action: 'PAUSE' | 'RESUME' | 'STOP') {
    if (!clock || pending) return;
    if (clock.id) void submit({ action, sessionId: clock.id });
    else if (action === 'STOP') { clearLegacy(); setClock(null); }
  }
  // Advance only the server-confirmed session. Pauses and legacy device timers earn no extra time.
  const running = snapshot?.session;
  const elapsed = running && !running.paused && (clock?.id === running.id || finished)
    ? Math.max(0, running.remainingSeconds - seconds) : 0;
  const focusSeconds = snapshot && Number.isSafeInteger(snapshot.focusSeconds)
    ? snapshot.focusSeconds + elapsed : null;
  return { section, minutes, clock, seconds, snapshot, elapsed, focusSeconds, finished, busy, ready, pending, notice, readFailed, configure,
    start, transition, refresh, acceptGoal, retry: () => pending ? submit(pending.command, pending.intent) : refresh() };
}
