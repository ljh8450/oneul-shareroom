import { ChoiceBar } from '../../shared/ui/ChoiceBar';
import { fromInputTime, SeoulDate } from '../../shared/ui/SeoulDate';
import { useEffect, useId, useRef } from 'react';
import type { ReactNode, Ref } from 'react';
import { meetingStatus } from './meetingApi';
import type { Meeting, MeetingWrite, Preparation, PreparationWrite } from './meetingApi';
import type { TeamMember } from '../team/teamApi';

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
    title: draft.title.trim(), startsAt: draft.start === 'NOW' ? 'NOW' : fromInputTime(draft.start), callUrl: draft.url.trim() || null,
    preparations: draft.preparations.map(preparationWrite),
  };
}

export function MeetingBadge({ meeting }: { meeting: Meeting }) {
  return <span className={'team-role meeting-badge meeting-badge-' + meeting.status.toLowerCase()}>
    {meetingStatus[meeting.status]}
  </span>;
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
          : '공통 준비'} · {item.dueAt ? <SeoulDate value={item.dueAt} /> : '기한 미정'}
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
    <div className="meeting-field">
      <span>시작 시간 (선택)</span>
      <div className="team-actions">
        <button type="button" className="team-secondary" aria-pressed={!start} onClick={() => onChange('', url)}>시간 미정</button>
        <button type="button" className="team-secondary" aria-pressed={start === 'NOW'} onClick={() => onChange('NOW', url)}>지금 시작</button>
      </div>
      <small className="team-meta" aria-live="polite">{start === 'NOW' ? '저장하는 순간 시작해요.' : start ? '선택한 시간으로 예약해요.' : '시간은 나중에 확정할 수 있어요.'}</small>
    </div>
    <label>시작 시각 (서울 기준)
      <input ref={startInput} type="datetime-local" value={start === 'NOW' ? '' : start} onChange={event => onChange(event.target.value, url)} />
    </label>
    <label><span>외부 회의 링크 <small aria-hidden="true">(선택)</small></span>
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
    <label><span>준비 제목 <small aria-hidden="true">(필수)</small></span>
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
      <span>기한</span>
      <ChoiceBar label="준비 기한 방식" value={draft.dueKind}
        options={[{ id: 'MEETING_START', label: '회차 시작까지' }, { id: 'FIXED', label: '직접 지정' }]}
        onChoose={dueKind => onChange({ dueKind })} />
      <small className="team-meta">{draft.dueKind === 'MEETING_START'
        ? '회차 시간이 바뀌면 기한도 함께 바뀌어요.' : '회차 시간이 바뀌어도 지정한 기한을 유지해요.'}</small>
    </div>
    {draft.dueKind === 'FIXED' && <label><span>준비 기한 (서울 기준) <small aria-hidden="true">(필수)</small></span>
      <input required type="datetime-local" value={draft.due} onChange={event => onChange({ due: event.target.value })} />
    </label>}
  </>;
}

export function MeetingFields({ draft, onChange, members, titleLabel, openSchedule, mobileStep, focusTitle = false }: {
  draft: MeetingDraft; onChange: (draft: MeetingDraft) => void; members: TeamMember[];
  titleLabel: string; openSchedule?: () => void; mobileStep?: string; focusTitle?: boolean;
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
    <div className="view-panel next-title" data-mobile-hidden={mobileStep && mobileStep !== '다음 회차' || undefined}>
      <label><span>{titleLabel} <small aria-hidden="true">(필수)</small></span>
        <input ref={title} data-ai-title required value={draft.title} onChange={event => onChange({ ...draft, title: event.target.value })} />
      </label>
      {openSchedule && <button type="button" className="team-secondary schedule-options" onClick={openSchedule}>
        {draft.start === 'NOW' ? '지금 시작' : draft.start ? draft.start.replace('T', ' ') : draft.url ? '링크 수정' : '시각·링크 설정'}
      </button>}
    </div>
    <div className="view-panel" data-schedule data-mobile-hidden={mobileStep && mobileStep !== '시각·링크' || undefined}>
      <ScheduleFields start={draft.start} url={draft.url} onChange={(start, url) => onChange({ ...draft, start, url })} />
    </div>
    <fieldset className="meeting-group" data-preparations data-mobile-hidden={mobileStep && mobileStep !== '준비' || undefined}>
      <legend>준비 항목 (선택)</legend>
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
