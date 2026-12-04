import { useEffect, useState } from 'react';

const duration = 25 * 60 * 1000;

function load(key: string) {
  try {
    const end = Number(localStorage.getItem(key));
    return Number.isSafeInteger(end) && end > 0 && end <= Date.now() + duration ? end : null;
  } catch {
    return null;
  }
}

export function FocusTimer({ accountId }: { accountId: string }) {
  const key = 'shareroom:focus-end:' + accountId;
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
      if (event.key === key || event.key === null) {
        setNow(Date.now());
        setEnd(load(key));
      }
    }
    window.addEventListener('storage', sync);
    return () => window.removeEventListener('storage', sync);
  }, [key]);

  function reset(next: number | null) {
    setNow(Date.now());
    setEnd(next);
    try {
      if (next === null) localStorage.removeItem(key);
      else localStorage.setItem(key, String(next));
    } catch {
      // The timer continues in this tab if browser storage is unavailable.
    }
  }

  return <section className="team-card planner-focus" aria-label="집중 타이머">
    <div><h2>25분 집중</h2>
      <time role="timer" dateTime={`PT${seconds}S`}>
        {String(Math.floor(seconds / 60)).padStart(2, '0')}:{String(seconds % 60).padStart(2, '0')}
      </time>
    </div>
    {end !== null && !running && <p role="status">집중 시간이 끝났어요.</p>}
    <button type="button" className="team-secondary" onClick={() => reset(running ? null : Date.now() + duration)}>
      {running ? '집중 중지' : '집중 시작'}
    </button>
  </section>;
}
