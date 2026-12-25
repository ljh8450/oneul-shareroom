import { useEffect, useRef, useState } from 'react';
import { fromInputTime, SeoulDate, toInputTime } from '../../shared/ui/SeoulDate';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { deletePlannerItem, getPlannerItem, savePlannerItem } from './todayApi';
import type { PlannerItem, PlannerKind, PlanFields } from './todayApi';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { PersonalDeviceHint, setPersonalReminder } from './ConnectedPlanner';
import { pendingWrite } from '../../shared/api/pendingWrite';

type Draft = { title: string; date: string; due: string; start: string; end: string; memo: string };

function suggestedStart(date: string) {
  const now = Date.now();
  const morning = date + 'T09:00';
  const local = toInputTime(new Date(now).toISOString());
  if (!local.startsWith(date) || local < morning) return morning;
  const halfHour = 30 * 60_000;
  const next = toInputTime(new Date(now - now % halfHour + halfHour).toISOString());
  return next.startsWith(date) ? next : date + 'T23:59';
}

function initialDraft(item: PlannerItem | null, date: string): Draft {
  const task = item && 'plannedDate' in item ? item : null;
  const event = item && 'startsAt' in item ? item : null;
  return {
    title: item?.title ?? '', memo: item?.memo ?? '', date: task ? task.plannedDate ?? '' : date,
    due: toInputTime(task?.dueAt ?? null), start: event ? toInputTime(event.startsAt) : suggestedStart(date),
    end: toInputTime(event?.endsAt ?? null),
  };
}

function asTime(value: string, original: string | null): string | null {
  return value === toInputTime(original) ? original : fromInputTime(value);
}

export function PlannerEditor({ kind, item, date, today, accountId, checkSession, close, onSaved }: {
  kind: PlannerKind; item: PlannerItem | null; date: string; today: string; accountId: string; checkSession: () => void;
  close: () => void; onSaved: (message: string, saved?: PlannerItem, created?: boolean) => void;
}) {
  const [baseline, setBaseline] = useState(item);
  const [draft, setDraft] = useState(() => initialDraft(item, date));
  const [duration, setDuration] = useState<number>();
  const [latest, setLatest] = useState<PlannerItem | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [lead, setLead] = useState('');
  const [retry, setRetry] = useState<{ saved: PlannerItem; at: string | null } | null>(null);
  const pending = useRef<{ request: string; key: string } | null>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  const titleField = useRef<HTMLInputElement>(null);
  const action = useTeamAction(checkSession);
  const label = kind === 'task' ? '할 일' : '개인 약속';
  const task = baseline && 'dueAt' in baseline ? baseline : null;
  const event = baseline && 'startsAt' in baseline ? baseline : null;
  const startsAt = asTime(draft.start, event?.startsAt ?? null);
  const endsAt = asTime(draft.end, event?.endsAt ?? null);
  const invalidTimes = kind === 'event' && !!startsAt && !!endsAt && Date.parse(endsAt) <= Date.parse(startsAt);
  const anchor = kind === 'event' ? startsAt : !task?.completedAt ? asTime(draft.due, task?.dueAt ?? null) : null;
  const reminderAt = anchor && lead && lead !== 'off' ? Date.parse(anchor) - Number(lead) * 60000 : null;
  const tooLate = reminderAt !== null && !(reminderAt > Date.now());
  const title = draft.title.trim();
  const titleError = [...title].length > 120 ? '제목은 120자까지 저장할 수 있어요.'
    : draft.title && !title ? '공백만으로는 저장할 수 없어요. 제목을 입력해 주세요.' : '';
  const longMemo = [...draft.memo].length > 1000;
  const valid = title && !titleError && !longMemo && !tooLate
    && (kind === 'task' || (startsAt && !invalidTimes));

  useEffect(() => {
    const node = dialog.current;
    const origin = document.activeElement;
    const viewport = window.visualViewport;
    function fitViewport() {
      if (!node || !viewport) return;
      node.style.setProperty('--planner-visible-height', viewport.height + 'px');
      node.style.setProperty('--planner-viewport-top', viewport.offsetTop + 'px');
    }
    fitViewport();
    viewport?.addEventListener('resize', fitViewport);
    viewport?.addEventListener('scroll', fitViewport);
    node?.showModal();
    return () => {
      viewport?.removeEventListener('resize', fitViewport);
      viewport?.removeEventListener('scroll', fitViewport);
      node?.close();
      if (origin instanceof HTMLElement && origin.isConnected) origin.focus();
    };
  }, []);

  function offset(input: string, minutes: number) {
    if (!input) return '';
    const result = new Date(Date.parse(input + 'Z') + minutes * 60000);
    return Number.isFinite(result.getTime()) && result.getUTCFullYear() <= 9999 ? result.toISOString().slice(0, 16) : '';
  }

  function shortcuts(field: 'date' | 'due' | 'start' | 'end', choices: [string, string, number?][]) {
    return <div className="date-shortcuts">
      {choices.map(([name, value, minutes]) => <button key={name} type="button"
        aria-pressed={minutes ? duration === minutes && !!value : draft[field] === value}
        disabled={!value && (field === 'start' || !!minutes)} onClick={() => change(field, value, minutes)}>{name}</button>)}
    </div>;
  }
  const tomorrow = offset(today + 'T00:00', 1440).slice(0, 10);
  const startTime = draft.start.slice(10) || 'T09:00';
  const planned = draft.date || date;

  function change(field: keyof Draft, value: string, minutes?: number) {
    if (field === 'due' && !value) setLead('');
    // Follow only an explicitly chosen duration, never a manually entered end or a task deadline.
    if (field === 'end') setDuration(minutes);
    setDraft(previous => field === 'start' && duration
      ? { ...previous, start: value, end: offset(value, duration) }
      : { ...previous, [field]: value });
    action.setError(null);
  }

  function continueEditing(keepChanges: boolean) {
    if (!latest) return;
    const original = initialDraft(baseline, date);
    const next = initialDraft(latest, date);
    if (keepChanges) {
      for (const key of Object.keys(original) as (keyof Draft)[]) {
        if (draft[key] !== original[key]) next[key] = draft[key];
      }
    }
    setBaseline(latest);
    setDuration(undefined);
    setLead('');
    setDraft(next);
    setLatest(null);
    action.setError(null);
    requestAnimationFrame(() => titleField.current?.focus());
  }

  async function saveReminder(saved: PlannerItem, at: string | null, signal: AbortSignal) {
    try {
      await setPersonalReminder(kind === 'task' ? 'TASK' : 'PERSONAL_EVENT', saved.id, at, accountId, signal);
      if (!signal.aborted) onSaved(at ? label + '과 알림을 저장했어요.' : label + '을 저장하고 알림을 껐어요.', saved);
    } catch (error) {
      // The item has already been committed. Retry only the reminder, never the creation.
      if (!signal.aborted) setRetry({ saved, at });
      throw error;
    }
  }

  function finishWithoutReminder() {
    if (retry) onSaved(label + '을 저장했어요. 항목의 알림 설정에서 예약 상태를 확인해 주세요.', retry.saved);
    else close();
  }

  function submit() {
    if (latest || (!deleting && !valid)) return;
    const common = { title, memo: draft.memo || null };
    const fields: PlanFields = kind === 'task'
      ? { ...common, plannedDate: draft.date || null, dueAt: asTime(draft.due, task?.dueAt ?? null) }
      : { ...common, startsAt: startsAt!, endsAt };
    const serialized = JSON.stringify(fields);
    if (pending.current?.request !== serialized) pending.current = { request: serialized, key: crypto.randomUUID() };
    const key = pending.current.key;
    void action.run(async signal => {
      try {
        let saved: PlannerItem | undefined;
        let created = false;
        if (deleting && baseline) await deletePlannerItem(kind, accountId, baseline, signal);
        else {
          const intent = baseline ? null : await pendingWrite(accountId, 'planner/' + kind, serialized, key);
          if (signal.aborted) return;
          if (intent) pending.current = { request: serialized, key: intent.key };
          const result = await savePlannerItem(kind, accountId, fields, baseline, intent?.key ?? key, signal);
          saved = result.item;
          created = result.created;
          intent?.complete();
        }
        if (signal.aborted) return;
        if (saved && lead && anchor) return saveReminder(saved, reminderAt === null ? null : new Date(reminderAt).toISOString(), signal);
        onSaved(deleting ? `${label}을 삭제했어요.` : `${label}을 저장했어요.`, saved, created);
      } catch (error) {
        if (signal.aborted) return;
        if (baseline && error instanceof TeamApiError && error.code === 'VERSION_CONFLICT') {
          const saved = await getPlannerItem(kind, baseline.id, signal);
          if (signal.aborted) return;
          setDeleting(false);
          setLatest(saved);
        } else throw error;
      }
    });
  }

  return <dialog ref={dialog} className="team-dialog planner-editor planner-quick-entry" aria-labelledby="planner-editor-heading"
    onCancel={event => { event.preventDefault(); if (!action.busy) finishWithoutReminder(); }}>
    <div className="planner-editor-heading">
      <h2 id="planner-editor-heading">{deleting ? `${label} 삭제` : `${label} ${baseline ? '편집' : '추가'}`}</h2>
      <div data-field-assist-slot />
    </div>
    {retry ? <div className="planner-form">
      <p role="alert">{label}을 저장했지만 알림 변경을 확인하지 못했어요. {action.error != null && teamErrorMessage(action.error)}</p>
      <div className="team-actions">
        <button type="button" className="team-primary" disabled={action.busy}
          onClick={() => void action.run(signal => saveReminder(retry.saved, retry.at, signal))}>알림만 다시 시도</button>
        <button type="button" className="team-secondary" disabled={action.busy} onClick={finishWithoutReminder}>목록으로</button>
      </div>
    </div> : <form className="planner-form" onSubmit={event => { event.preventDefault(); submit(); }}>
      {deleting ? <p>‘{baseline?.title}’을 목록에서 삭제할까요?</p> :
        <fieldset disabled={action.busy || !!latest} className="planner-fields">
          <label>{label} 제목<input ref={titleField} autoFocus required value={draft.title} enterKeyHint="done"
            aria-invalid={!!titleError || undefined} aria-describedby={titleError ? 'planner-title-error' : undefined}
            onChange={event => change('title', event.target.value)} /></label>
          {titleError && <p id="planner-title-error" className="team-error" role="alert">{titleError}</p>}
          <div className="date-block">
            {kind === 'task' ? <>
              <label>할 날짜<input type="date" min="0001-01-01" max="9999-12-31" value={draft.date}
                onChange={event => change('date', event.target.value)} /></label>
              {shortcuts('date', [['오늘', today], ['내일', tomorrow], ['날짜 미정', '']])}
            </> : <>
              <label>시작 시각<input type="datetime-local" required min="0001-01-01T00:00" max="9999-12-31T23:59"
                value={draft.start} onChange={event => change('start', event.target.value)} /></label>
              {shortcuts('start', [['오늘', today + startTime], ['내일', tomorrow ? tomorrow + startTime : '']])}
            </>}
          </div>
          <div className="date-block">
            {kind === 'task' ? <>
              <label>기한 (선택)<input type="datetime-local" min="0001-01-01T00:00" max="9999-12-31T23:59"
                value={draft.due} onChange={event => change('due', event.target.value)} /></label>
              {shortcuts('due', [['기한 없음', ''], [draft.date ? '당일 18시' : '선택일 18시', planned + 'T18:00'],
                ['23:59', planned + 'T23:59']])}
              <small className="team-meta">{task?.dueAt && !draft.due
                ? '기한을 지우면 이 할 일의 알림도 꺼져요.'
                : '할 날짜와 기한은 따로 정해요. 기한 알림은 서울 기준이에요.'}</small>
              {draft.due && draft.date && draft.due.slice(0, 10) < draft.date &&
                <small className="team-error" role="status">기한이 할 날짜보다 빨라요.</small>}
            </> : <>
              <label>종료 시각 (선택)<input type="datetime-local" min="0001-01-01T00:00" max="9999-12-31T23:59"
                value={draft.end} aria-invalid={invalidTimes || undefined} aria-describedby={invalidTimes ? 'planner-end-error' : undefined}
                onChange={event => change('end', event.target.value)} /></label>
              {shortcuts('end', [['종료 미정', ''], ['+30분', offset(draft.start, 30), 30], ['+1시간', offset(draft.start, 60), 60]])}
              {invalidTimes ? <small id="planner-end-error" className="team-error" role="alert">종료 시각은 시작 시각 이후로 입력해 주세요.</small>
                : <small className="team-meta">서울 기준 · {startsAt && endsAt ? '약속 시간 ' + Math.round((Date.parse(endsAt) - Date.parse(startsAt)) / 60000) + '분' : '시작 시각만 정해도 돼요.'}</small>}
            </>}
          </div>
          {anchor && <div className="date-block">
            <label className="planner-reminder-quick">개인 알림<select value={lead} onChange={e => setLead(e.target.value)}>
              <option value="">{baseline ? '현재 설정 유지' : '알림 없음'}</option>
              <option value="0">{kind === 'event' ? '시작' : '기한'} 시각</option>
              <option value="10">10분 전</option>
              <option value="30">30분 전</option>
              <option value="60">1시간 전</option>
              {baseline && <option value="off">알림 끄기</option>}
            </select></label>
            {tooLate ? <small role="alert" className="team-error">알림 시각이 지났어요. 지금보다 늦게 설정해 주세요.</small>
              : reminderAt !== null && <>
                <small>알림 예약 · <SeoulDate value={new Date(reminderAt).toISOString()} /></small>
                <PersonalDeviceHint link={false} />
              </>}
          </div>}
          <div className="planner-memo-field">
            <label htmlFor="planner-memo">메모 (선택)</label>
            <textarea id="planner-memo" rows={2} value={draft.memo} aria-invalid={longMemo || undefined}
              aria-describedby={longMemo ? 'planner-memo-error' : undefined} onChange={event => change('memo', event.target.value)} />
          </div>
          {longMemo && <p id="planner-memo-error" className="team-error" role="alert">메모는 1,000자까지 저장할 수 있어요.</p>}
        </fieldset>}
      {latest && <div className="today-conflict">
        <p role="alert">다른 기기에서 이 항목을 바꿨어요. 최신 값을 확인해 주세요.</p>
        <strong>{latest.title}</strong>
        <p>{'startsAt' in latest ? <>
          시작 <SeoulDate value={latest.startsAt} />{latest.endsAt && <> · 종료 <SeoulDate value={latest.endsAt} /></>}
        </> : <>할 날짜 {latest.plannedDate ?? '미정'} · {latest.dueAt ? <SeoulDate value={latest.dueAt} /> : '기한 미정'}</>}</p>
        <p>메모 {latest.memo || '없음'}</p>
        <div className="team-actions">
          <button type="button" className="team-secondary" onClick={() => continueEditing(false)}>최신 값 불러오기</button>
          <button type="button" className="team-secondary" onClick={() => continueEditing(true)}>내 변경 이어서 편집</button>
        </div>
      </div>}
      {action.error != null && <p className="team-error" role="alert">{teamErrorMessage(action.error)}</p>}
      <div className="team-actions">
        {!latest && <button className={deleting ? 'team-danger' : 'team-primary'}
          disabled={action.busy || (!deleting && !valid)}>{deleting ? '삭제 확정' : '저장'}</button>}
        <button type="button" className="team-secondary" disabled={action.busy} onClick={() => {
          if (deleting) { setDeleting(false); action.setError(null); }
          else close();
        }}>{deleting ? '돌아가기' : '닫기'}</button>
        {baseline && !deleting && !latest && <button type="button" className="team-text-button team-danger-text"
          disabled={action.busy} onClick={() => { setDeleting(true); action.setError(null); }}>삭제</button>}
      </div>
    </form>}
  </dialog>;
}
