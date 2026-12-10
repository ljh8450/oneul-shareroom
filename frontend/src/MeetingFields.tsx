import { useEffect, useId, useRef } from 'react';
import type { FormEvent, ReactNode, Ref } from 'react';
import { meetingError, meetingStatus } from './meetingApi';
import type { Meeting, MeetingWrite, Preparation, PreparationWrite } from './meetingApi';
import type { TeamMember } from './features/team/teamApi';

const dateTime = new Intl.DateTimeFormat('ko-KR', {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'Asia/Seoul',
});
const inputTime = new Intl.DateTimeFormat('sv-SE', {
  dateStyle: 'short', timeStyle: 'short', timeZone: 'Asia/Seoul',
});

export const toInputTime = (value: string | null) => value ? inputTime.format(new Date(value)).replace(' ', 'T') : '';
export const fromInputTime = (value: string) => value ? value + (value.length === 16 ? ':00' : '') + '+09:00' : null;

export type PreparationDraft = { title: string; assignee: string; dueKind: PreparationWrite['dueKind']; due: string };
export type MeetingDraft = { title: string; start: string; url: string; preparations: (PreparationDraft & { id: string })[] };
export const emptyPreparation: PreparationDraft = { title: '', assignee: '', dueKind: 'MEETING_START', due: '' };
export const emptyMeeting: MeetingDraft = { title: '', start: '', url: '', preparations: [] };

export function preparationWrite(draft: PreparationDraft): PreparationWrite {
  return {
    title: draft.title.trim(), assigneeMembershipId: draft.assignee || null, dueKind: draft.dueKind,
    fixedDueAt: draft.dueKind === 'FIXED' ? fromInputTime(draft.due) : null,
  };
}

export function meetingWrite(draft: MeetingDraft): MeetingWrite {
  return {
    title: draft.title.trim(), startsAt: fromInputTime(draft.start), callUrl: draft.url.trim() || null,
    preparations: draft.preparations.map(preparationWrite),
  };
}

export function MeetingDate({ value }: { value: string }) {
  return <time dateTime={value}>{dateTime.format(new Date(value))} · 서울</time>;
}

export function MeetingBadge({ meeting }: { meeting: Meeting }) {
  return <span className={'team-role meeting-badge meeting-badge-' + meeting.status.toLowerCase()}>
    {meetingStatus[meeting.status]}
  </span>;
}

export function MeetingError({ error }: { error: unknown }) {
  return error != null ? <p className="team-message team-error" role="alert">{meetingError(error)}</p> : null;
}

export function PreparationList({ items, members, renderAction }: {
  items: Preparation[]; members: TeamMember[]; renderAction?: (item: Preparation) => ReactNode;
}) {
  if (!items.length) return <p>등록된 준비가 없어요.</p>;
  return <ul className="meeting-preparations">
    {items.map(item => <li key={item.id}>
      <strong id={'preparation-' + item.id} tabIndex={-1}>{item.title}</strong>
      <p className="team-meta">
        {item.assigneeMembershipId
          ? members.find(member => member.membershipId === item.assigneeMembershipId)?.displayName ?? '이전 멤버'
          : '공통 준비'} · {item.dueAt ? <MeetingDate value={item.dueAt} /> : '기한 미정'}
      </p>
      {renderAction?.(item)}
    </li>)}
  </ul>;
}

export function ScheduleFields({ start, url, onChange, focusStart = false }: {
  start: string; url: string; onChange: (start: string, url: string) => void; focusStart?: boolean;
}) {
  const startInput = useRef<HTMLInputElement>(null);
  useEffect(() => { if (focusStart) startInput.current?.focus(); }, [focusStart]);
  return <div className="meeting-fields">
    <label>시작 시각 (서울 기준)
      <input ref={startInput} type="datetime-local" value={start} onChange={event => onChange(event.target.value, url)} />
    </label>
    <label>외부 회의 링크
      <input type="url" value={url} onChange={event => onChange(start, event.target.value)} placeholder="https://" />
    </label>
  </div>;
}

export function missingAssignee(draft: PreparationDraft, members: TeamMember[]) {
  return !!draft.assignee && !members.some(member => member.membershipId === draft.assignee);
}

export function PreparationFields({ draft, members, titleRef, onChange }: {
  draft: PreparationDraft; members: TeamMember[]; titleRef?: Ref<HTMLInputElement>;
  onChange: (change: Partial<PreparationDraft>) => void;
}) {
  const id = useId();
  const missing = missingAssignee(draft, members);
  return <>
    <label>준비 제목
      <input ref={titleRef} required value={draft.title} onChange={event => onChange({ title: event.target.value })} />
    </label>
    <div className="meeting-field">
      <label htmlFor={id + '-assignee'}>담당자</label>
      <select id={id + '-assignee'} value={draft.assignee} aria-invalid={missing || undefined}
        onChange={event => onChange({ assignee: event.target.value })}>
        <option value="">공통 준비</option>
        {missing && <option value={draft.assignee} disabled>제외된 멤버 · 담당자를 다시 선택하세요</option>}
        {members.map(member => <option key={member.membershipId} value={member.membershipId}>{member.displayName}</option>)}
      </select>
    </div>
    <div className="meeting-field">
      <label htmlFor={id + '-due'}>기한</label>
      <select id={id + '-due'} value={draft.dueKind}
        onChange={event => onChange({ dueKind: event.target.value === 'FIXED' ? 'FIXED' : 'MEETING_START' })}>
        <option value="MEETING_START">회차 시작까지</option>
        <option value="FIXED">직접 지정</option>
      </select>
    </div>
    {draft.dueKind === 'FIXED' && <label>준비 기한 (서울 기준)
      <input required type="datetime-local" value={draft.due} onChange={event => onChange({ due: event.target.value })} />
    </label>}
  </>;
}

export function MeetingFields({ draft, onChange, members, titleLabel, focusTitle = false }: {
  draft: MeetingDraft; onChange: (draft: MeetingDraft) => void; members: TeamMember[];
  titleLabel: string; focusTitle?: boolean;
}) {
  const title = useRef<HTMLInputElement>(null);
  const newPreparation = useRef<string | null>(null);
  const preparationTitle = useRef<HTMLInputElement>(null);

  useEffect(() => { if (focusTitle) title.current?.focus(); }, [focusTitle]);
  useEffect(() => {
    if (newPreparation.current) {
      preparationTitle.current?.focus();
      newPreparation.current = null;
    }
  }, [draft.preparations.length]);

  function changePreparation(id: string, change: Partial<PreparationDraft>) {
    onChange({ ...draft, preparations: draft.preparations.map(item => item.id === id ? { ...item, ...change } : item) });
  }

  return <div className="meeting-fields">
    <label>{titleLabel}
      <input ref={title} required value={draft.title} onChange={event => onChange({ ...draft, title: event.target.value })} />
    </label>
    <ScheduleFields start={draft.start} url={draft.url} onChange={(start, url) => onChange({ ...draft, start, url })} />
    <fieldset className="meeting-group">
      <legend>준비 항목</legend>
      {draft.preparations.map(item => <div className="meeting-preparation-edit" key={item.id}>
        <PreparationFields draft={item} members={members}
          titleRef={newPreparation.current === item.id ? preparationTitle : null}
          onChange={change => changePreparation(item.id, change)} />
        <button className="team-text-button team-danger-text" type="button"
          onClick={() => onChange({ ...draft, preparations: draft.preparations.filter(value => value.id !== item.id) })}>
          준비 삭제
        </button>
      </div>)}
      <button className="team-secondary" disabled={draft.preparations.length >= 30} type="button" onClick={() => {
        const id = crypto.randomUUID();
        newPreparation.current = id;
        onChange({ ...draft, preparations: [...draft.preparations, { ...emptyPreparation, id }] });
      }}>준비 추가</button>
    </fieldset>
  </div>;
}

export function MeetingHeading({ children }: { children: ReactNode }) {
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => { heading.current?.focus({ preventScroll: true }); }, []);
  return <h1 ref={heading} tabIndex={-1}>{children}</h1>;
}

export function ConfirmationDialog({ title, description, confirm, button, close, busy, error, destructive = true }: {
  title: string; description: ReactNode; confirm: (event: FormEvent) => void;
  button: string; close: () => void; busy: boolean; error: unknown; destructive?: boolean;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const dialogTitle = useId();
  useEffect(() => {
    const node = dialog.current;
    const trigger = document.activeElement;
    node?.showModal();
    return () => {
      node?.close();
      if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus();
    };
  }, []);
  return <dialog className="team-dialog" ref={dialog} aria-labelledby={dialogTitle} onCancel={event => {
    event.preventDefault();
    if (!busy) close();
  }}>
    <h2 id={dialogTitle}>{title}</h2>
    <p>{description}</p>
    <MeetingError error={error} />
    <form className="team-actions" onSubmit={confirm}>
      <button className="team-secondary" type="button" autoFocus disabled={busy} onClick={close}>돌아가기</button>
      <button className={destructive ? 'team-danger' : 'team-primary'} disabled={busy}>{busy ? '처리 중' : button}</button>
    </form>
  </dialog>;
}
