import { useCallback, useId, useRef, useState } from 'react';
import { getAttendance, getAvailability, hasErrorStatus, setAttendance, setAvailability } from './meetingApi';
import type { AttendanceEntry, AttendanceStatus } from './meetingApi';
import { fromInputTime, SeoulDate, toInputTime } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import type { TeamMember } from '../team/teamApi';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

type CoordinationProps = {
  teamId: string; meetingId: string; accountId: string; members: TeamMember[];
  verified: boolean; checkSession: () => void; recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
  dataRevision: number;
};

export function MeetingAvailability({ teamId, meetingId, accountId, members, verified, checkSession, recheck,
    membershipId, selectCandidate, scheduleEditing, dataRevision }: CoordinationProps & {
  membershipId: string; scheduleEditing: boolean;
  selectCandidate?: (value: string, button: HTMLButtonElement) => void;
}) {
  const read = useCallback((signal: AbortSignal) => getAvailability(teamId, meetingId, signal), [teamId, meetingId]);
  const { result, checking, reload, update } = useTeamQuery(read, true, checkSession, true, dataRevision);
  const action = useTeamAction(checkSession);
  const [draft, setDraft] = useState<{ id: string; input: string; original?: string }[] | null>(null);
  const [notice, setNotice] = useState('');
  const heading = useId();
  const trigger = useRef<HTMLButtonElement>(null);
  const enabled = verified && !checking && !action.busy;

  function close() {
    setDraft(null);
    requestAnimationFrame(() => trigger.current?.focus());
  }

  return <section className="meeting-summary-block meeting-fields" aria-labelledby={heading}>
    <h3 id={heading}>가능 시각</h3>
    {result.kind === 'loading' ? <p role="status">후보를 불러오고 있어요.</p> : null}
    {result.kind === 'error' || (result.kind === 'ready' && result.refreshFailure) ? <>
      <RequestError error={result.kind === 'error' ? result.error : result.refreshFailure?.error} />
      <button type="button" className="team-secondary" onClick={reload}>후보 다시 불러오기</button>
    </> : null}
    {result.kind === 'ready' && !result.refreshFailure && <>
      {result.data.items.length ? <ul className="meeting-preparations">
        {result.data.items.map(item => <li key={item.membershipId}>
          <strong>{members.find(member => member.membershipId === item.membershipId)?.displayName ?? '팀 멤버'}</strong>
          <ul className="meeting-candidate-list">
            {item.candidateTimes.map(time => <li key={time}>
              {selectCandidate ? <button className="team-text-button" type="button" disabled={!enabled || scheduleEditing}
                aria-label={toInputTime(time).replace('T', ' ') + ' 후보로 일정 편집'}
                onClick={event => selectCandidate(time, event.currentTarget)}><SeoulDate value={time} /></button>
                : <SeoulDate value={time} />}
            </li>)}
          </ul>
        </li>)}
      </ul> : <p>아직 제안된 시각이 없어요.</p>}
      {!draft && <div className="team-actions">
        <button ref={trigger} type="button" className="team-secondary" disabled={!enabled} onClick={() => {
          const mine = result.data.items.find(item => item.membershipId === membershipId);
          setNotice('');
          action.setError(null);
          setDraft(mine?.candidateTimes.map(original => ({ id: crypto.randomUUID(), original, input: toInputTime(original) }))
            ?? [{ id: crypto.randomUUID(), input: '' }]);
        }}>내 가능 시각 편집</button>
      </div>}
      {draft && <form className="meeting-editor" aria-label="내 가능 시각" onSubmit={event => {
        event.preventDefault();
        void action.run(async signal => {
          const candidateTimes = draft.map(item =>
            item.original && toInputTime(item.original) === item.input ? item.original : fromInputTime(item.input));
          if (!candidateTimes.every(time => time !== null)) return;
          try {
            const saved = await setAvailability(teamId, meetingId, accountId, candidateTimes, signal);
            if (signal.aborted) return;
            update(previous => ({
              items: [...previous.items.filter(item => item.membershipId !== membershipId), ...(saved.candidateTimes.length ? [saved] : [])],
            }));
            setNotice(saved.candidateTimes.length ? '가능 시각을 저장했어요.' : '가능 시각 제안을 철회했어요.');
            close();
          } catch (error) {
            await recheck(error, signal);
            throw error;
          }
        });
      }}>
        <fieldset className="meeting-plain meeting-fields" disabled={!enabled}>
          {draft.map((candidate, index) => <div key={candidate.id} className="meeting-inline-actions">
            <label>후보 {index + 1} (서울 기준)
              <input autoFocus={index === 0} required type="datetime-local" value={candidate.input} onChange={event =>
                setDraft(draft.map(item => item.id === candidate.id ? { ...item, input: event.target.value } : item))} />
            </label>
            <button className="team-text-button" type="button" aria-label={'후보 ' + (index + 1) + ' 삭제'}
              onClick={() => setDraft(draft.filter(item => item.id !== candidate.id))}>삭제</button>
          </div>)}
          <div className="team-actions">
            <button className="team-secondary" type="button" disabled={draft.length >= 20}
              onClick={() => setDraft([...draft, { id: crypto.randomUUID(), input: '' }])}>시각 추가</button>
            <button className="team-primary">{draft.length ? '가능 시각 저장' : '제안 철회'}</button>
            <button className="team-text-button" type="button" onClick={close}>닫기</button>
          </div>
        </fieldset>
        <RequestError error={action.error} />
      </form>}
    </>}
    {notice && <p role="status" className="team-message">{notice}</p>}
  </section>;
}

const attendanceLabels: Record<AttendanceStatus, string> = { PRESENT: '참석', ABSENT: '불참', UNKNOWN: '미확인' };

export function MeetingAttendance({ teamId, meetingId, accountId, members, leader, verified, checkSession, recheck, dataRevision, onSaved }:
    CoordinationProps & { leader: boolean; onSaved: () => void }) {
  const read = useCallback((signal: AbortSignal) => getAttendance(teamId, meetingId, signal), [teamId, meetingId]);
  const { result, checking, reload, update } = useTeamQuery(read, true, checkSession, true, dataRevision);
  const action = useTeamAction(checkSession);
  const [draft, setDraft] = useState<{ version: number; edits: Record<string, AttendanceStatus> } | null>(null);
  const [notice, setNotice] = useState('');
  const attendanceId = useId();
  const enabled = verified && !checking && !action.busy;

  return <section className="team-card" aria-label="참석 기록">
    <h2>참석 기록</h2>
    {result.kind === 'loading' ? <p role="status">참석을 불러오고 있어요.</p> : null}
    {result.kind === 'error' || (result.kind === 'ready' && result.refreshFailure) ? <>
      <RequestError error={result.kind === 'error' ? result.error : result.refreshFailure?.error} />
      <button type="button" className="team-secondary" onClick={reload}>참석 다시 불러오기</button>
    </> : null}
    {result.kind === 'ready' && !result.refreshFailure && (() => {
      const { data } = result;
      const changed = !!draft && draft.version !== data.version;
      function save(confirmed: boolean) {
        void action.run(async signal => {
          const entries: AttendanceEntry[] = data.entries.map(entry => ({
            ...entry, status: draft?.edits[entry.membershipId] ?? entry.status,
          }));
          try {
            const saved = await setAttendance(teamId, meetingId, accountId,
              { entries, expectedVersion: draft?.version ?? data.version, confirmed }, signal);
            if (signal.aborted) return;
            setDraft(null);
            update(() => saved);
            onSaved();
            setNotice(confirmed ? '참석 기록을 확정했어요.' : '참석 기록을 임시 저장했어요.');
          } catch (error) {
            if (!signal.aborted && hasErrorStatus(error, 409)) reload();
            await recheck(error, signal);
            throw error;
          }
        });
      }

      return <>
        <p className="team-meta">{data.confirmedAt
          ? <>확정 · <SeoulDate value={data.confirmedAt} /></>
          : '확정 전'}</p>
        {leader ? <div className="meeting-fields">
          {data.entries.map(entry => <div className="meeting-field" key={entry.membershipId}>
            <label htmlFor={attendanceId + entry.membershipId}>
              {members.find(member => member.membershipId === entry.membershipId)?.displayName ?? '팀 멤버'}
            </label>
            <select id={attendanceId + entry.membershipId} disabled={!enabled || changed}
              value={draft?.edits[entry.membershipId] ?? entry.status} onChange={event => {
              const status = event.target.value as AttendanceStatus;
              setNotice('');
              setDraft({ version: data.version, edits: { ...draft?.edits, [entry.membershipId]: status } });
            }}>
              {Object.entries(attendanceLabels).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select>
          </div>)}
          {changed && <p role="status">다른 화면의 최신 참석 기록을 불러왔어요. 변경 내용을 다시 확인해 주세요.</p>}
          <div className="team-actions">
            <button type="button" className="team-secondary" disabled={!enabled || changed || !draft}
              onClick={() => save(false)}>임시 저장</button>
            <button type="button" className="team-primary" disabled={!enabled || changed || (!!data.confirmedAt && !draft)}
              onClick={() => save(true)}>참석 확정</button>
            {changed && <button type="button" className="team-secondary" disabled={!enabled} onClick={() => {
              setDraft(null);
              action.setError(null);
            }}>최신 참석 확인</button>}
          </div>
        </div> : <p>내 참석 상태 · {attendanceLabels[data.entries[0]?.status ?? 'UNKNOWN']}</p>}
      </>;
    })()}
    <RequestError error={action.error} />
    {notice && <p role="status" className="team-message">{notice}</p>}
  </section>;
}
