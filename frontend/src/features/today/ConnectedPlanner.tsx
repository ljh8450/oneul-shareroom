import './today.css';
import { createContext, useCallback, useContext, useState } from 'react';
import { readTeamJson, teamErrorMessage, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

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
  return <div className="item-reminder"><button className="team-text-button" type="button" aria-expanded={open} onClick={() => setOpen(!open)} aria-label="개인 알림 설정">알림 설정</button>
    {open && <TargetView path={'/api/planner/reminder-targets/' + kind + '/' + id}/>}</div>;
}
export function ReminderDestination({ id }: { id: string }) {
  return <section className="team-card"><h1>개인 알림</h1><TargetView path={'/api/planner/reminders/' + id} detail/></section>;
}
