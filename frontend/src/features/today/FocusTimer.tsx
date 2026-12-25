import { useEffect, useRef, useState } from 'react';

const minute = 60_000;
const maxMinutes = 180;

function valid(value: number) {
  return Number.isInteger(value) && value >= 1 && value <= maxMinutes;
}

function preference(key: string) {
  try {
    const value = Number(localStorage.getItem(key));
    if (valid(value)) return value;
  } catch { /* Private browsing may disable storage. */ }
  return 25;
}

function load(key: string) {
  try {
    const end = Number(localStorage.getItem(key));
    return Number.isSafeInteger(end) && end > 0 && end <= Date.now() + maxMinutes * minute ? end : null;
  } catch {
    return null;
  }
}

export function FocusTimer({ accountId }: { accountId: string }) {
  const key = 'shareroom:focus-end:' + accountId;
  const setting = 'shareroom:focus-minutes:' + accountId;
  const [minutes, setMinutes] = useState(() => preference(setting));
  const [draft, setDraft] = useState('');
  const [temporary, setTemporary] = useState(false);
  const [editing, setEditing] = useState(false);
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => { if (editing) dialog.current?.showModal(); }, [editing]);
  const duration = minutes * minute;
  const [end, setEnd] = useState(() => load(key));
  const [now, setNow] = useState(Date.now);
  const remaining = end === null ? duration : Math.max(0, end - now);
  const seconds = Math.ceil(remaining / 1000);
  const running = end !== null && remaining > 0;

  useEffect(() => {
    if (!running) return;
    const tick = window.setInterval(() => setNow(Date.now()), 250);
    return () => window.clearInterval(tick);
  }, [running]);

  useEffect(() => {
    function sync(event: StorageEvent) {
      if (event.key === setting || event.key === null) setMinutes(preference(setting));
      if (event.key === key || event.key === null) {
        dialog.current?.close();
        setNow(Date.now());
        setEnd(load(key));
      }
    }
    window.addEventListener('storage', sync);
    return () => window.removeEventListener('storage', sync);
  }, [key, setting]);

  function reset(next: number | null) {
    setNow(Date.now());
    setEnd(next);
    try {
      if (next === null) localStorage.removeItem(key);
      else localStorage.setItem(key, String(next));
    } catch {
      setTemporary(true);
    }
  }

  return <section className="team-card planner-focus" aria-label="집중 타이머" data-running={running}>
    <div>
      <svg className="focus-dial" aria-hidden="true" viewBox="0 0 36 36">
        <circle cx="18" cy="18" r="15" strokeOpacity=".25" />
        <circle cx="18" cy="18" r="15" pathLength="100" strokeDasharray={Math.min(100, 100 * remaining / duration) + ' 100'} />
        <path d="M18 9v9l5 3" strokeWidth="2" />
      </svg>
      <h2>{minutes}분 집중</h2>
      <time role="timer" dateTime={`PT${seconds}S`}>
        {String(Math.floor(seconds / 60)).padStart(2, '0')}:{String(seconds % 60).padStart(2, '0')}
      </time>
    </div>
    {end !== null && !running && <p role="status">집중 시간이 끝났어요.</p>}
    <span className="focus-controls">
      {!running && <button type="button" className="team-text-button" onClick={() => {
        setDraft(String(minutes));
        setEditing(true);
      }}>시간 설정</button>}
      <button type="button" className="team-secondary" onClick={() => reset(running ? null : Date.now() + duration)}>
        {running ? '집중 중지' : '집중 시작'}
      </button>
    </span>
    {temporary && <p role="status">이 탭에서만 유지돼요.</p>}
    {editing && <dialog ref={dialog} onClose={() => setEditing(false)} className="team-dialog focus-settings" aria-labelledby="focus-title">
      <form onSubmit={event => {
        event.preventDefault();
        const value = Number(draft);
        if (running || !valid(value)) return;
        setMinutes(value);
        reset(null);
        try { localStorage.setItem(setting, String(value)); } catch { setTemporary(true); }
        dialog.current?.close();
      }}>
        <h2 id="focus-title">집중 시간 설정</h2>
        <div className="focus-presets">
          {[15, 25, 45, 60].map(value => <button key={value} type="button" className="team-secondary"
            aria-pressed={Number(draft) === value} onClick={() => setDraft(String(value))}>{value}분</button>)}
        </div>
        <label htmlFor="focus-minutes">직접 입력 (1~180분)</label>
        <input id="focus-minutes" type="number" inputMode="numeric" min={1} max={maxMinutes} step={1}
          required onFocus={event => event.target.select()} value={draft} onChange={event => setDraft(event.target.value)} />
        <div className="team-actions">
          <button type="button" className="team-secondary" onClick={() => dialog.current?.close()}>취소</button>
          <button className="team-primary" disabled={!valid(Number(draft))}>적용</button>
        </div>
      </form>
    </dialog>}
  </section>;
}
