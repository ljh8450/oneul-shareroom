import './today.css';
import { createContext, useCallback, useContext, useState } from 'react';
import { readTeamJson, teamErrorMessage, write } from './teamApi';
import { useTeamAction, useTeamQuery } from './useTeamRequests';

type Session = { accountId: string; checkSession: () => void };
export const PlannerSession = createContext<Session | null>(null);
function usePlannerSession() {
  const value = useContext(PlannerSession);
  if (!value) throw new Error('Planner session required');
  return value;
}
type Kind = 'TASK' | 'PERSONAL_EVENT' | 'ROUTINE_ENTRY';
type Reminder = { id: string; enabled: boolean; remindAt: string | null; status: string };
type Target = { title: string; anchor: string; targetType: Kind; targetId: string; reminder: Reminder | null };
const names = { TASK: '할 일', PERSONAL_EVENT: '개인 약속', ROUTINE_ENTRY: '루틴' };
const display = (at: string) => new Date(at).toLocaleString('ko-KR', { timeZone: 'Asia/Seoul', hour12: false });
const seoulInput = (at: string) => new Date(Date.parse(at) + 9 * 3600000).toISOString().slice(0, 16);

function ReminderForm({ target, onSaved }: { target: Target; onSaved: (reminder: Reminder) => void }) {
  const { accountId, checkSession } = usePlannerSession();
  const action = useTeamAction(checkSession);
  const [time, setTime] = useState(seoulInput(target.reminder?.remindAt ?? target.anchor));
  const [notice, setNotice] = useState('');
  function save(at: string | null) {
    void action.run(async signal => {
      const response = await write('/api/planner/reminders/' + target.targetType + '/' + target.targetId, accountId, signal, {
        method: 'PUT', body: JSON.stringify({ enabled: at !== null, remindAt: at }),
      });
      const saved: Reminder = await response.json();
      if (!signal.aborted) {
        setNotice(at ? '알림 시각을 저장했어요.' : '알림을 껐어요.');
        setTime(seoulInput(saved.remindAt ?? target.anchor));
        onSaved(saved);
      }
    });
  }
  const reminder = target.reminder;
  return <div className="planner-form">
    <p>{reminder?.enabled && reminder.remindAt ? <>알림 · <time dateTime={reminder.remindAt}>{display(reminder.remindAt)}</time>
      {reminder.status === 'DELIVERED' ? ' · 전송됨' : reminder.status === 'EXPIRED' ? ' · 만료' : ''}</> : '알림 꺼짐'}</p>
    <form onSubmit={e => { e.preventDefault(); save(new Date(time + ':00+09:00').toISOString()); }}>
      <label>알림 시각 (서울) <input type="datetime-local" required value={time} onChange={e => setTime(e.target.value)}/></label>
      <button className="team-secondary" disabled={action.busy}>{reminder?.enabled ? '시각 변경' : '알림 켜기'}</button>
    </form>
    {reminder?.enabled && <div className="team-actions">
      <button className="team-secondary" disabled={action.busy} onClick={() =>
        save(new Date(Math.max(Date.now(), Date.parse(reminder.remindAt!)) + 600000).toISOString())}>10분 미루기</button>
      <button className="team-text-button" disabled={action.busy} onClick={() => save(null)}>이 항목 알림 끄기</button>
    </div>}
    <a className="team-text-link" href="/notifications">수신 기기 설정</a>
    {action.error != null && <p role="alert">{teamErrorMessage(action.error)}</p>}
    {notice && <p role="status">{notice}</p>}
  </div>;
}

function TargetView({ path, detail = false }: { path: string; detail?: boolean }) {
  const { checkSession } = usePlannerSession();
  const read = useCallback((signal: AbortSignal) => readTeamJson<Target>(path, signal), [path]);
  const query = useTeamQuery(read, true, checkSession);
  if (query.result.kind === 'error') return <p role="alert">이 계정에서 항목을 열 수 없어요. <button onClick={query.reload}>다시 확인</button></p>;
  if (query.result.kind !== 'ready') return <p role="status">항목을 확인하고 있어요.</p>;
  const item = query.result.data;
  const day = seoulInput(item.anchor).slice(0, 10);
  const link = item.targetType === 'TASK' ? '/today#task-' + item.targetId
    : '/today#date-' + day + '-' + (item.targetType === 'PERSONAL_EVENT' ? 'event-' : 'routine-') + item.targetId;
  return <>{detail && <><p>{names[item.targetType]}</p><h2>{item.title}</h2><p>{display(item.anchor)} · 서울</p><a className="team-text-link" href={link}>플래너에서 항목 열기</a></>}
    <ReminderForm key={item.targetId} target={item} onSaved={reminder => query.update(current => ({ ...current, reminder }))}/></>;
}
export function ItemReminder({ kind, id }: { kind: Kind; id: string }) {
  const [open, setOpen] = useState(false);
  return <div><button className="team-text-button" type="button" aria-expanded={open} onClick={() => setOpen(!open)}>개인 알림 설정</button>
    {open && <TargetView path={'/api/planner/reminder-targets/' + kind + '/' + id}/>}</div>;
}
export function ReminderDestination({ id }: { id: string }) {
  return <section className="team-card"><h1>개인 알림</h1><TargetView path={'/api/planner/reminders/' + id} detail/></section>;
}
type Connection = { id: string; status: string; lastSyncedAt: string | null };
type Appointment = { id: string; title: string; startsAt: string; endsAt: string; allDay: boolean };
export function ExternalCalendar({ date }: { date: string }) {
  const { accountId, checkSession } = usePlannerSession();
  const action = useTeamAction(checkSession);
  const read = useCallback(async (signal: AbortSignal) => {
    const connections = await readTeamJson<{ items: Connection[] }>('/api/calendar/connections', signal);
    const items = connections.items.length ? (await readTeamJson<{ items: Appointment[] }>('/api/calendar/items?date=' + date, signal)).items : [];
    return { connection: connections.items[0], items };
  }, [date]);
  const query = useTeamQuery(read, true, checkSession);
  const result = query.result.kind === 'ready' ? query.result.data : null;
  const link = result?.connection;
  const feedback = new URLSearchParams(location.search).get('calendar');
  function change(method: 'connect' | 'sync' | 'disconnect') {
    void action.run(async signal => {
      if (method === 'connect') {
        const response = await write('/api/calendar/connections', accountId, signal, { method: 'POST', body: JSON.stringify({ provider: 'GOOGLE' }) });
        const { authorizationUrl } = await response.json();
        if (!signal.aborted && new URL(authorizationUrl).origin === 'https://accounts.google.com') location.assign(authorizationUrl);
      } else if (link) {
        await write('/api/calendar/connections/' + link.id + (method === 'sync' ? '/sync' : ''), accountId, signal,
          { method: method === 'sync' ? 'POST' : 'DELETE' });
        if (!signal.aborted) query.reload();
      }
    });
  }
  return <section className="team-card planner-section" aria-label="외부 캘린더"><h2>외부 캘린더</h2>
    {feedback === 'incomplete' && <p role="status">연결이 완료되지 않았어요. 원할 때 다시 동의할 수 있어요.</p>}
    {query.result.kind === 'loading' && <p role="status">캘린더를 확인하고 있어요.</p>}
    {query.result.kind === 'error' && <p role="alert">캘린더를 불러오지 못했어요. <button onClick={query.reload}>다시 확인</button></p>}
    {result && (link ? <>
      <p>Google 기본 캘린더 · 읽기 전용{link.lastSyncedAt && ' · 마지막 갱신 ' + display(link.lastSyncedAt)}</p>
      {link.status === 'ERROR' && <p role="alert">갱신에 실패했어요. 다시 갱신하거나 연결을 해제한 뒤 다시 연결해 주세요.</p>}
      <div className="team-actions"><button className="team-secondary" disabled={action.busy} onClick={() => change('sync')}>지금 갱신</button>
        <button className="team-text-button" disabled={action.busy} onClick={() => change('disconnect')}>연결 해제</button></div>
      {result.items.length ? <ul>{result.items.map(i => <li key={i.id}><strong>{i.title}</strong> · Google 캘린더 · {i.allDay ? '종일' : display(i.startsAt)}</li>)}</ul>
        : <p>이 날짜에 가져온 외부 약속이 없어요.</p>}
    </> : <><p>동의하면 기본 캘린더의 지난 30일과 앞으로 90일 약속을 가져옵니다.</p>
      <button className="team-secondary" disabled={action.busy} onClick={() => change('connect')}>Google 캘린더 연결</button></>)}
    {action.error != null && <p role="alert">{teamErrorMessage(action.error)}</p>}
  </section>;
}
