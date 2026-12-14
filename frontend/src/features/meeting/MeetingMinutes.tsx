import { RichText } from '../RichText';
import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { getAttendance, getMaterials, getMinutes, getMinutesById, getMinutesDraft, hasErrorStatus, publishMinutes, saveMinutesDraft } from './meetingApi';
import type { Meeting, MinutesDraft, MinutesFields, MinutesPublication } from './meetingApi';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { fromInputTime, SeoulDate, toInputTime } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { notifyAbsent } from '../notice/noticeApi';
import { meetingPath } from '../../teamEntry';
import type { TeamMember } from '../team/teamApi';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

function initialFields(meeting: Meeting, draft: MinutesDraft | null): MinutesFields {
  return draft?.content.fields ?? {
    title: Array.from(meeting.title + ' 회의록').slice(0, 120).join(''),
    notes: meeting.summary ?? '', decision: '', templateMaterialId: null, assigneeMembershipId: null,
    dueAt: null, nextStartsAt: null,
  };
}

export function MeetingMinutes({ meeting, accountId, leader, members, verified, checkSession, recheck, dataRevision, linkedId }: {
  meeting: Meeting; accountId: string; leader: boolean; members: TeamMember[]; verified: boolean;
  checkSession: () => void; recheck: (error: unknown, signal: AbortSignal) => Promise<void>; dataRevision: number;
  linkedId: string | null;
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
  const attendanceRead = useCallback((signal: AbortSignal) => getAttendance(teamId, id, signal), [teamId, id]);
  const attendance = useTeamQuery(attendanceRead, leader && meeting.status === 'COMPLETED', checkSession, true, dataRevision);
  const action = useTeamAction(checkSession);
  const [editing, setEditing] = useState<{ version: number; fields: MinutesFields } | null>(null);
  const [notice, setNotice] = useState('');
  const [includeAbsence, setIncludeAbsence] = useState(false);
  const [absenceReview, setAbsenceReview] = useState<{ publicationId: string; key: string } | null>(null);
  const [sentPublication, setSentPublication] = useState<string | null>(null);
  const pending = useRef<{ version: number; id: string; notify: boolean; key: string } | null>(null);
  const editTrigger = useRef<HTMLButtonElement>(null);
  const fieldsId = useId();
  const enabled = verified && !checking && !action.busy;
  const canNotify = !attendance.checking && attendance.result.kind === 'ready' && !attendance.result.refreshFailure
    && !!attendance.result.data.confirmedAt;

  if (linkedId) return <LinkedMinutes key={linkedId} teamId={teamId} meetingId={id}
    publicationId={linkedId} checkSession={checkSession} verified={verified} />;

  if (result.kind === 'loading') return <section className="team-card" aria-label="회의록">
    <h2>회의록</h2><p role="status">회의록을 불러오고 있어요.</p>
  </section>;
  if (result.kind === 'error' || result.refreshFailure) return <section className="team-card" aria-label="회의록">
    <h2>회의록</h2><RequestError error={result.kind === 'error' ? result.error : result.refreshFailure?.error} />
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
    if (pending.current?.id !== draft.id || pending.current.version !== draft.version || pending.current.notify !== includeAbsence) {
      pending.current = { id: draft.id, version: draft.version, notify: includeAbsence, key: crypto.randomUUID() };
    }
    try {
      const saved = await publishMinutes(teamId, id, accountId, draft, includeAbsence, pending.current.key, signal);
      if (signal.aborted) return;
      update(previous => ({ ...previous, publication: saved }));
      if (includeAbsence) setSentPublication(saved.id);
      setNotice(includeAbsence ? '팀 회의록을 게시했어요. 불참 안내 결과는 팀 공지 내역에서 확인할 수 있어요.'
        : '팀 회의록을 게시했어요.');
      setIncludeAbsence(false);
    } catch (error) {
      if (!signal.aborted && hasErrorStatus(error, 409)) {
        attendance.reload();
        reload();
      }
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
        {canPublish && <div className="meeting-fields notice-check">
          <label><input type="checkbox" checked={includeAbsence} disabled={!enabled || !canNotify}
            onChange={event => setIncludeAbsence(event.target.checked)} />확정된 불참자에게 회의록 안내</label>
          {!canNotify && !attendance.checking && <p className="team-meta">참석을 확정한 뒤 불참 안내를 보낼 수 있어요.</p>}
        </div>}
        <div className="team-actions">
          <button ref={editTrigger} type="button" className="team-secondary" disabled={!enabled} onClick={beginEdit}>
            {draft ? '회의록 초안 편집' : '회의록 초안 작성'}
          </button>
          {canPublish && <button type="button" className="team-primary" disabled={!enabled || (includeAbsence && !canNotify)}
            onClick={() => void action.run(publish)}>팀에 회의록 게시</button>}
          {publication && publication.id !== sentPublication && <button type="button" className="team-secondary"
            disabled={!enabled || !canNotify} onClick={() => {
              setNotice('');
              action.setError(null);
              setAbsenceReview({ publicationId: publication.id, key: crypto.randomUUID() });
            }}>게시된 회의록 불참 안내</button>}
        </div>
        {publication && !canPublish && !canNotify && !attendance.checking
          && <p className="team-meta">참석을 확정한 뒤 불참 안내를 보낼 수 있어요.</p>}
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
    {leader && absenceReview && <ConfirmationDialog title="불참자에게 회의록을 안내할까요?"
      description="확정된 불참자 중 이 게시본의 안내를 받지 않은 멤버의 알림함에 보냅니다."
      button="불참 안내 보내기" destructive={false} busy={!enabled} error={action.error} close={() => setAbsenceReview(null)}
      confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          try {
            const dispatch = await notifyAbsent(teamId, id, absenceReview.publicationId, accountId, absenceReview.key, signal);
            if (signal.aborted) return;
            setSentPublication(absenceReview.publicationId);
            setAbsenceReview(null);
            setNotice(dispatch.recipientCount ? `이 회의록의 불참 안내를 받은 멤버는 ${dispatch.recipientCount}명이에요.`
              : '안내를 받을 확정 불참자가 없어요.');
          } catch (error) {
            await recheck(error, signal);
            throw error;
          }
        });
      }} />}
    {!absenceReview && <RequestError error={action.error} />}
    {notice && <p className="team-message" role="status">{notice}</p>}
  </section>;
}

function LinkedMinutes({ teamId, meetingId, publicationId, verified, checkSession }: {
  teamId: string; meetingId: string; publicationId: string; verified: boolean; checkSession: () => void;
}) {
  const read = useCallback((signal: AbortSignal) => getMinutesById(teamId, meetingId, publicationId, signal),
    [teamId, meetingId, publicationId]);
  const query = useTeamQuery(read, verified, checkSession, true);
  const heading = useRef<HTMLHeadingElement>(null);
  const ready = verified && query.result.kind === 'ready' && !query.result.refreshFailure && !query.checking;
  useEffect(() => { if (ready) heading.current?.focus(); }, [ready]);

  return <section className="team-card" aria-label="알림의 회의록">
    <h2 ref={heading} tabIndex={-1}>알림의 회의록</h2>
    {query.checking && <p role="status">회의록을 확인하고 있어요.</p>}
    {ready && query.result.kind === 'ready' && <PublishedMinutes publication={query.result.data} />}
    {query.result.kind === 'error' && <RequestError error={query.result.error} />}
    {query.result.kind === 'ready' && query.result.refreshFailure && <RequestError error={query.result.refreshFailure.error} />}
    <a className="team-text-link" href={meetingPath(teamId, meetingId)}>최신 회의록 보기</a>
  </section>;
}

function PublishedMinutes({ publication }: { publication: MinutesPublication }) {
  return <div className="meeting-summary-block">
    <h3>{publication.title}</h3>
    <p className="team-meta">게시 · <SeoulDate value={publication.publishedAt} /></p>
    <dl className="meeting-minutes-content">
      {publication.blocks.map(block => <div key={block.title}>
        <dt>{block.title}</dt>
        <dd className="meeting-summary">{block.title === '기한' || block.title === '다음 시각'
          ? <SeoulDate value={block.body} /> : <RichText text={block.body} />}</dd>
      </div>)}
    </dl>
  </div>;
}
