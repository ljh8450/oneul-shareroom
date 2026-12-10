import { useEffect, useRef, useState } from 'react';
import { fromInputTime, MeetingDate, toInputTime } from '../../MeetingFields';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { deletePlannerItem, getPlannerItem, savePlannerItem } from './todayApi';
import type { PlannerItem, PlannerKind, PlanFields } from './todayApi';
import { useTeamAction } from '../../shared/api/useTeamRequests';

type Draft = { title: string; date: string; due: string; start: string; end: string; memo: string };

function initialDraft(item: PlannerItem | null, date: string): Draft {
  const task = item && 'plannedDate' in item ? item : null;
  const event = item && 'startsAt' in item ? item : null;
  return {
    title: item?.title ?? '', memo: item?.memo ?? '', date: task ? task.plannedDate ?? '' : date,
    due: toInputTime(task?.dueAt ?? null), start: event ? toInputTime(event.startsAt) : date + 'T09:00',
    end: toInputTime(event?.endsAt ?? null),
  };
}

function asTime(value: string, original: string | null): string | null {
  return value === toInputTime(original) ? original : fromInputTime(value);
}

export function PlannerEditor({ kind, item, date, accountId, checkSession, close, onSaved }: {
  kind: PlannerKind; item: PlannerItem | null; date: string; accountId: string; checkSession: () => void;
  close: () => void; onSaved: (message: string) => void;
}) {
  const [baseline, setBaseline] = useState(item);
  const [draft, setDraft] = useState(() => initialDraft(item, date));
  const [latest, setLatest] = useState<PlannerItem | null>(null);
  const [deleting, setDeleting] = useState(false);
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
  const title = draft.title.trim();
  const valid = title && [...title].length <= 120 && [...draft.memo].length <= 1000
    && (kind === 'task' || (startsAt && !invalidTimes));

  useEffect(() => {
    const node = dialog.current;
    const origin = document.activeElement;
    node?.showModal();
    return () => {
      node?.close();
      if (origin instanceof HTMLElement && origin.isConnected) origin.focus();
    };
  }, []);

  function change(field: keyof Draft, value: string) {
    setDraft(previous => ({ ...previous, [field]: value }));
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
    setDraft(next);
    setLatest(null);
    action.setError(null);
    requestAnimationFrame(() => titleField.current?.focus());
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
        if (deleting && baseline) await deletePlannerItem(kind, accountId, baseline, signal);
        else await savePlannerItem(kind, accountId, fields, baseline, key, signal);
        if (!signal.aborted) onSaved(deleting ? `${label}을 삭제했어요.` : `${label}을 저장했어요.`);
      } catch (error) {
        if (signal.aborted) return;
        if (baseline && error instanceof TeamApiError && error.code === 'VERSION_CONFLICT') {
          const saved = await getPlannerItem(kind, baseline.id, signal);
          if (signal.aborted) return;
          setDeleting(false);
          setLatest(saved);
        } else {
          throw error;
        }
      }
    });
  }

  return <dialog ref={dialog} className="team-dialog planner-editor" aria-labelledby="planner-editor-heading"
    onCancel={event => { event.preventDefault(); if (!action.busy) close(); }}>
    <h2 id="planner-editor-heading">{deleting ? `${label} 삭제` : `${label} ${baseline ? '편집' : '추가'}`}</h2>
    <form className="planner-form" onSubmit={event => { event.preventDefault(); submit(); }}>
      {deleting ? <p>‘{baseline?.title}’을 목록에서 삭제할까요?</p> :
        <fieldset disabled={action.busy || !!latest} className="planner-fields">
          <label>{label} 제목<input ref={titleField} autoFocus required value={draft.title}
            onChange={event => change('title', event.target.value)} /></label>
          {kind === 'task' ? <>
            <label>할 날짜<input type="date" min="0001-01-01" max="9999-12-31" value={draft.date}
              onChange={event => change('date', event.target.value)} /></label>
            <label>기한 (선택)<input type="datetime-local" min="0001-01-01T00:00" max="9999-12-31T23:59"
              value={draft.due} onChange={event => change('due', event.target.value)} /></label>
          </> : <>
            <label>시작 시각<input type="datetime-local" required min="0001-01-01T00:00" max="9999-12-31T23:59"
              value={draft.start} onChange={event => change('start', event.target.value)} /></label>
            <label>종료 시각 (선택)<input type="datetime-local" min="0001-01-01T00:00" max="9999-12-31T23:59"
              value={draft.end} onChange={event => change('end', event.target.value)} /></label>
          </>}
          <p className="team-meta">{kind === 'task' ? '할 날짜와 기한은 각각 비워 둘 수 있어요. 시각은 서울 기준이에요.' : '시작·종료는 서울 기준이에요.'}</p>
          <div className="planner-memo-field">
            <label htmlFor="planner-memo">메모 (선택)</label>
            <textarea id="planner-memo" rows={2} value={draft.memo} onChange={event => change('memo', event.target.value)} />
          </div>
          {invalidTimes && <p className="team-error" role="alert">종료 시각은 시작 시각 이후로 입력해 주세요.</p>}
          {([...title].length > 120 || [...draft.memo].length > 1000) &&
            <p className="team-error" role="alert">제목은 120자, 메모는 1,000자까지 저장할 수 있어요.</p>}
        </fieldset>}
      {latest && <div className="today-conflict">
        <p role="alert">다른 기기에서 이 항목을 바꿨어요. 최신 값을 확인해 주세요.</p>
        <strong>{latest.title}</strong>
        <p>{'startsAt' in latest ? <>
          시작 <MeetingDate value={latest.startsAt} />{latest.endsAt && <> · 종료 <MeetingDate value={latest.endsAt} /></>}
        </> : <>할 날짜 {latest.plannedDate ?? '미정'} · {latest.dueAt ? <MeetingDate value={latest.dueAt} /> : '기한 미정'}</>}</p>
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
    </form>
  </dialog>;
}
