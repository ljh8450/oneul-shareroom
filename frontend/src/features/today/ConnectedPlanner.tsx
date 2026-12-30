import './today.css';
import { MobileIcon } from '../../MobileIcon';
import { createContext, useCallback, useContext, useId, useState } from 'react';
import { readTeamJson, teamErrorMessage, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { toInputTime, fromInputTime } from '../../shared/ui/SeoulDate';
import { DeviceState } from '../push/devicePush';
import { ReminderDevice } from '../push/ReminderDevice';
import { notificationsPath } from '../../teamEntry';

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
const display = (at: string) => toInputTime(at).replace('T', ' ');

export function PersonalDeviceHint({ link = true }: { link?: boolean }) {
  return <ReminderDevice device={useContext(DeviceState)} settingsLink={link && '수신 기기 설정'} />;
}

export async function setPersonalReminder(kind: Kind, id: string, at: string | null, accountId: string, signal: AbortSignal) {
  const response = await write('/api/planner/reminders/' + kind + '/' + id, accountId, signal, {
    method: 'PUT', body: JSON.stringify({ enabled: at !== null, remindAt: at }),
  });
  return await response.json() as Reminder;
}

function ReminderForm({ target, onSaved, refresh, checking, refreshFailed }: {
  target: Target; onSaved: (reminder: Reminder) => void; refresh: () => void; checking: boolean; refreshFailed: boolean;
}) {
  const { accountId, checkSession } = usePlannerSession();
  const timeId = useId();
  const action = useTeamAction(checkSession);
  const [draft, setDraft] = useState<string | null>(null);
  const time = draft ?? toInputTime(target.reminder?.remindAt ?? target.anchor);
  const [notice, setNotice] = useState('');
  const [invalid, setInvalid] = useState('');
  function change(value: string) {
    setDraft(value);
    setInvalid('');
    setNotice('');
    action.setError(null);
  }
  function save(at: string | null) {
    if (checking) return;
    setNotice('');
    setInvalid('');
    if (at !== null && !(Date.parse(at) > Date.now())) {
      setInvalid('지금보다 늦은 알림 시각을 선택해 주세요.');
      return;
    }
    void action.run(async signal => {
      const saved = await setPersonalReminder(target.targetType, target.targetId, at, accountId, signal);
      if (!signal.aborted) {
        setNotice(at ? '알림 시각을 저장했어요.' : '알림을 껐어요.');
        setDraft(null);
        onSaved(saved);
      }
    });
  }
  const reminder = target.reminder;
  const registrationRequired = reminder?.enabled && reminder.remindAt && reminder.status === 'REGISTRATION_REQUIRED';
  const label = registrationRequired ? '기기 재등록 필요' : reminder?.status === 'DELIVERED' ? '푸시 접수'
    : reminder?.status === 'EXPIRED' ? '만료' : '예약';
  const anchorLabel = target.targetType === 'TASK' ? '기한' : '시작';
  return <div className="planner-form reminder-form">
    <p aria-live="polite">{reminder?.enabled && reminder.remindAt ? <>알림 · <time dateTime={reminder.remindAt}>{display(reminder.remindAt)}</time>
      {' '}{registrationRequired ? <strong className="reminder-registration-label">· {label}</strong> : '· ' + label}</> : '알림 꺼짐'}</p>
    <div className="team-actions">
      <button className="team-text-button" type="button" disabled={checking || action.busy}
        onClick={() => { setNotice(''); refresh(); }}>{checking ? '상태 확인 중' : '상태 새로고침'}</button>
    </div>
    {refreshFailed && !checking && <p role="alert">최신 상태를 확인하지 못했어요. 이전 상태를 표시하고 있어요.</p>}
    {target.targetType === 'ROUTINE_ENTRY' && <small>이 날짜에만 적용돼요. 반복 알림은 루틴 설정에서 변경하세요.</small>}
    <form data-field-assist-group onSubmit={e => {
      e.preventDefault();
      const at = fromInputTime(time);
      if (!at || !Number.isFinite(Date.parse(at)) || toInputTime(at) !== time) {
        setInvalid('알림 날짜와 시각을 확인해 주세요.');
        return;
      }
      save(at);
    }}>
      <div className="alarm-time-heading"><label htmlFor={timeId}>알림 시각 (서울)</label><span data-field-assist-slot /></div>
      <input id={timeId} type="datetime-local" required disabled={action.busy} value={time}
        onChange={e => change(e.target.value)}/>
      <div className="date-shortcuts">
        {[0, 10, 30].map(minutes => {
          const at = Date.parse(target.anchor) - minutes * 60000;
          const next = toInputTime(new Date(at).toISOString());
          return <button type="button" key={minutes} aria-pressed={time === next}
            disabled={action.busy || at <= Date.now()} onClick={() => change(next)}>
            {minutes ? minutes + '분 전' : anchorLabel + ' 시각'}</button>;
        })}
      </div>
      <button className="team-secondary" disabled={action.busy || checking}>{reminder?.enabled ? '시각 변경' : '알림 켜기'}</button>
      {invalid && <small className="team-error" role="alert">{invalid}</small>}
    </form>
    {reminder?.enabled && <div className="team-actions">
      <button className="team-secondary" disabled={action.busy || checking} onClick={() =>
        save(new Date(Math.max(Date.now(), Date.parse(reminder.remindAt!)) + 600000).toISOString())}>10분 미루기</button>
      <button className="team-text-button" disabled={action.busy || checking} onClick={() => save(null)}>이 항목 알림 끄기</button>
    </div>}
    {registrationRequired ? <div className="reminder-device reminder-registration" data-gap="true" role="status">
      <span>모든 기기의 수신 주소가 만료됐어요. 수신 기기 설정에서 알림을 다시 켜 주세요.</span>
      <a className="team-text-link" href={notificationsPath} data-reminder-id={reminder.id}>수신 기기 설정</a>
    </div> : <PersonalDeviceHint />}
    {action.error != null && <p role="alert">{teamErrorMessage(action.error)}</p>}
    {notice && <p role="status">{notice}</p>}
  </div>;
}

function TargetView({ path, detail = false }: { path: string; detail?: boolean }) {
  const { checkSession } = usePlannerSession();
  const read = useCallback((signal: AbortSignal) => readTeamJson<Target>(path, signal), [path]);
  const query = useTeamQuery(read, true, checkSession, true);
  if (query.result.kind === 'error') return <p role="alert">이 계정에서 항목을 열 수 없어요. <button onClick={query.reload}>다시 확인</button></p>;
  if (query.result.kind !== 'ready') return <p role="status">항목을 확인하고 있어요.</p>;
  const item = query.result.data;
  const day = toInputTime(item.anchor).slice(0, 10);
  const link = item.targetType === 'TASK' ? '/today#task-' + item.targetId
    : '/today#date-' + day + '-' + (item.targetType === 'PERSONAL_EVENT' ? 'event-' : 'routine-') + item.targetId;
  return <>{detail && <><p>{names[item.targetType]}</p><h2>{item.title}</h2><p>{display(item.anchor)} · 서울</p><a className="team-text-link" href={link}>플래너에서 항목 열기</a></>}
    <ReminderForm key={item.targetType + item.targetId} target={item} refresh={query.reload} checking={query.checking}
      refreshFailed={!!query.result.refreshFailure} onSaved={reminder => query.update(current => ({ ...current, reminder }))}/></>;
}
export function ItemReminder({ kind, id }: { kind: Kind; id: string }) {
  const [open, setOpen] = useState(false);
  return <div className="item-reminder"><button className="team-text-button" type="button" aria-expanded={open} onClick={() => setOpen(!open)} aria-label="개인 알림 설정">
    <MobileIcon name="bell" /><span>개인 알림</span></button>
    {open && <TargetView key={kind + id} path={'/api/planner/reminder-targets/' + kind + '/' + id}/>}</div>;
}
export function ReminderDestination({ id }: { id: string }) {
  return <section className="team-card"><h1>개인 알림</h1><TargetView key={id} path={'/api/planner/reminders/' + id} detail/></section>;
}
