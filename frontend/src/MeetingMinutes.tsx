import { useCallback, useId, useRef, useState } from 'react';
import { getMaterials, getMinutes, getMinutesDraft, hasErrorStatus, publishMinutes, saveMinutesDraft } from './meetingApi';
import type { Meeting, MinutesDraft, MinutesFields, MinutesPublication } from './meetingApi';
import { fromInputTime, MeetingDate, MeetingError, toInputTime } from './MeetingFields';
import type { TeamMember } from './teamApi';
import { useTeamAction, useTeamQuery } from './useTeamRequests';

function initialFields(meeting: Meeting, draft: MinutesDraft | null): MinutesFields {
  return draft?.content.fields ?? {
    title: Array.from(meeting.title + ' 회의록').slice(0, 120).join(''),
    notes: meeting.summary ?? '', decision: '', templateMaterialId: null, assigneeMembershipId: null,
    dueAt: null, nextStartsAt: null,
  };
}

export function MeetingMinutes({ meeting, accountId, leader, members, verified, checkSession, recheck, dataRevision }: {
  meeting: Meeting; accountId: string; leader: boolean; members: TeamMember[]; verified: boolean;
  checkSession: () => void; recheck: (error: unknown, signal: AbortSignal) => Promise<void>; dataRevision: number;
}) {
  const { teamId, id } = meeting;
  const read = useCallback(async (signal: AbortSignal) => {
    const [publication, { draft }, { items }] = await Promise.all([
      getMinutes(teamId, id, signal),
      leader ? getMinutesDraft(teamId, id, signal) : { draft: null },
      leader ? getMaterials(teamId, signal) : { items: [] },
    ]);
    return { publication, draft, templates: items.filter(item => item.kind === 'TEMPLATE') };
  }, [teamId, id, leader]);
  const { result, checking, reload, update } = useTeamQuery(read, true, checkSession, true, dataRevision);
  const action = useTeamAction(checkSession);
  const [editing, setEditing] = useState<{ version: number; fields: MinutesFields } | null>(null);
  const [notice, setNotice] = useState('');
  const pending = useRef<{ version: number; id: string; key: string } | null>(null);
  const editTrigger = useRef<HTMLButtonElement>(null);
  const fieldsId = useId();
  const enabled = verified && !checking && !action.busy;

  if (result.kind === 'loading') return <section className="team-card" aria-label="회의록">
    <h2>회의록</h2><p role="status">회의록을 불러오고 있어요.</p>
  </section>;
  if (result.kind === 'error' || result.refreshFailure) return <section className="team-card" aria-label="회의록">
    <h2>회의록</h2><MeetingError error={result.kind === 'error' ? result.error : result.refreshFailure?.error} />
    <button type="button" className="team-secondary" onClick={reload}>회의록 다시 불러오기</button>
  </section>;

  const { draft, publication, templates } = result.data;
  const canPublish = meeting.status === 'COMPLETED' && draft && draft.content.fields.decision.trim()
    && draft.version !== publication?.draftVersion;
  const fields = editing?.fields;
  const changedElsewhere = editing !== null && editing.version !== (draft?.version ?? 1);
  const template = templates.find(item => item.id === fields?.templateMaterialId);

  function beginEdit() {
    setNotice('');
    action.setError(null);
    setEditing({ version: draft?.version ?? 1, fields: initialFields(meeting, draft) });
  }

  function closeEdit() {
    setEditing(null);
    requestAnimationFrame(() => editTrigger.current?.focus());
  }

  function change(change: Partial<MinutesFields>) {
    setEditing(previous => previous && { ...previous, fields: { ...previous.fields, ...change } });
  }

  async function save(signal: AbortSignal) {
    if (!editing || changedElsewhere) return;
    try {
      const saved = await saveMinutesDraft(teamId, id, accountId, { ...editing.fields, expectedVersion: editing.version }, signal);
      if (signal.aborted) return;
      update(previous => ({ ...previous, draft: saved }));
      setNotice('팀장에게만 보이는 초안을 저장했어요.');
      closeEdit();
    } catch (error) {
      if (!signal.aborted && hasErrorStatus(error, 409)) reload();
      await recheck(error, signal);
      throw error;
    }
  }

  async function publish(signal: AbortSignal) {
    if (!draft) return;
    if (pending.current?.id !== draft.id || pending.current.version !== draft.version) {
      pending.current = { id: draft.id, version: draft.version, key: crypto.randomUUID() };
    }
    try {
      const saved = await publishMinutes(teamId, id, accountId, draft, pending.current.key, signal);
      if (signal.aborted) return;
      update(previous => ({ ...previous, publication: saved }));
      setNotice('팀 회의록을 게시했어요.');
    } catch (error) {
      if (!signal.aborted && hasErrorStatus(error, 409)) reload();
      await recheck(error, signal);
      throw error;
    }
  }

  return <section className="team-card" aria-label="회의록">
    <h2>회의록</h2>
    {publication ? <PublishedMinutes publication={publication} /> : <p>게시된 회의록이 없어요.</p>}
    {leader && <>
      {!fields && <>
        {draft && <div className="meeting-summary-block">
          <h3>저장된 초안 · 팀장만</h3>
          <p>{draft.content.fields.title}</p>
          {draft.content.fields.decision && <p className="meeting-summary">{draft.content.fields.decision}</p>}
          {meeting.status !== 'COMPLETED' && <p className="team-meta">회차 마무리 후 게시할 수 있어요.</p>}
        </div>}
        <div className="team-actions">
          <button ref={editTrigger} type="button" className="team-secondary" disabled={!enabled} onClick={beginEdit}>
            {draft ? '회의록 초안 편집' : '회의록 초안 작성'}
          </button>
          {canPublish && <button type="button" className="team-primary" disabled={!enabled}
            onClick={() => void action.run(publish)}>팀에 회의록 게시</button>}
        </div>
      </>}
      {fields && <form className="meeting-editor" aria-label="회의록 초안" onSubmit={event => {
        event.preventDefault();
        void action.run(save);
      }}>
        <fieldset className="meeting-plain meeting-fields" disabled={!enabled}>
          <label>회의록 제목<input autoFocus required maxLength={120} value={fields.title}
            onChange={event => change({ title: event.target.value })} /></label>
          <div className="meeting-field">
            <label htmlFor={fieldsId + '-template'}>참고할 팀 양식</label>
            <select id={fieldsId + '-template'} value={fields.templateMaterialId ?? ''}
              onChange={event => change({ templateMaterialId: event.target.value || null })}>
              <option value="">양식 선택 안 함</option>
              {fields.templateMaterialId && !template && <option disabled value={fields.templateMaterialId}>공개가 철회된 양식</option>}
              {templates.map(item => <option key={item.id} value={item.id}>{item.title}</option>)}
            </select>
          </div>
          {template && <a className="team-text-link" href={template.url} target="_blank" rel="noopener noreferrer">양식 원문 열기 ↗</a>}
          <label>작성 메모 · 팀장만<textarea maxLength={4000} rows={3} value={fields.notes}
            onChange={event => change({ notes: event.target.value })} /></label>
          {fields.notes.trim() && !fields.decision.trim() && <div className="team-actions">
            <button type="button" className="team-secondary" onClick={() => change({ decision: fields.notes })}>
              작성 메모를 결정 사항에 복사
            </button>
          </div>}
          <label>결정 사항<textarea maxLength={4000} rows={4} value={fields.decision}
            onChange={event => change({ decision: event.target.value })} /></label>
          <div className="meeting-field">
            <label htmlFor={fieldsId + '-assignee'}>회의록 담당자</label>
            <select id={fieldsId + '-assignee'} value={fields.assigneeMembershipId ?? ''}
              onChange={event => change({ assigneeMembershipId: event.target.value || null })}>
              <option value="">담당 미정</option>
              {fields.assigneeMembershipId && !members.some(member => member.membershipId === fields.assigneeMembershipId)
                && <option disabled value={fields.assigneeMembershipId}>이전 멤버 · 담당자를 다시 선택하세요</option>}
              {members.map(member => <option key={member.membershipId} value={member.membershipId}>{member.displayName}</option>)}
            </select>
          </div>
          <label>회의록에 적을 기한 (서울 기준)<input type="datetime-local" value={toInputTime(fields.dueAt)}
            onChange={event => change({ dueAt: fromInputTime(event.target.value) })} /></label>
          <label>회의록에 적을 다음 시각 (서울 기준)<input type="datetime-local" value={toInputTime(fields.nextStartsAt)}
            onChange={event => change({ nextStartsAt: fromInputTime(event.target.value) })} /></label>
          {changedElsewhere && <p role="status">다른 화면에서 초안이 변경됐어요. 입력 내용을 확인한 뒤 최신 초안을 열 수 있어요.</p>}
          <div className="team-actions">
            <button className="team-primary" disabled={changedElsewhere}>초안 저장</button>
            {changedElsewhere && <button type="button" className="team-secondary" onClick={beginEdit}>최신 초안 열기</button>}
            <button type="button" className="team-text-button" onClick={closeEdit}>닫기</button>
          </div>
        </fieldset>
      </form>}
    </>}
    <MeetingError error={action.error} />
    {notice && <p className="team-message" role="status">{notice}</p>}
  </section>;
}

function PublishedMinutes({ publication }: { publication: MinutesPublication }) {
  return <div className="meeting-summary-block">
    <h3>{publication.title}</h3>
    <p className="team-meta">게시 · <MeetingDate value={publication.publishedAt} /></p>
    <dl className="meeting-minutes-content">
      {publication.blocks.map(block => <div key={block.title}>
        <dt>{block.title}</dt>
        <dd className="meeting-summary">{block.title === '기한' || block.title === '다음 시각'
          ? <MeetingDate value={block.body} /> : block.body}</dd>
      </div>)}
    </dl>
  </div>;
}
