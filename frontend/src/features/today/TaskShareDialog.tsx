import { useCallback, useEffect, useRef, useState } from 'react';
import { SeoulDate, toInputTime } from '../../shared/ui/SeoulDate';
import { getMeetings, meetingStatus, type Meeting } from '../meeting/meetingApi';
import { listTeams } from '../team/teamApi';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { meetingPath } from '../../teamEntry';
import { shareTask } from './taskShareApi';
import type { SharePreview } from './taskShareApi';
import { getPersonalTask } from './todayApi';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

function meetingLabel(meeting: Meeting) {
  const time = meeting.startsAt || meeting.completedAt;
  const when = time ? toInputTime(time).replace('T', ' ') + ' · ' : '';
  const status = !meeting.startsAt && meeting.completedAt ? '마무리 시각' : meetingStatus[meeting.status];
  return when + status + ' · ' + meeting.title;
}

export function TaskShareDialog({ taskId, accountId, checkSession, onClose }: {
  taskId: string; accountId: string; checkSession: () => void; onClose: () => void;
}) {
  const [teamId, setTeamId] = useState('');
  const [meetingId, setMeetingId] = useState('');
  const [includeDue, setIncludeDue] = useState(false);
  const [preview, setPreview] = useState<SharePreview | null>(null);
  const [saved, setSaved] = useState(false);
  const [notice, setNotice] = useState('');
  const dialog = useRef<HTMLDialogElement>(null);
  const pending = useRef<{ body: string; key: string } | null>(null);
  const action = useTeamAction(checkSession);
  const read = useCallback(async (signal: AbortSignal) => {
    const [task, teams, list] = await Promise.all([getPersonalTask(taskId, signal), listTeams(signal),
      teamId ? getMeetings(teamId, signal) : Promise.resolve(null)]);
    return { task, teams: teams.items, meetings: list ? [...(list.current ? [list.current] : []), ...list.recent] : [] };
  }, [taskId, teamId]);
  const query = useTeamQuery(read, !saved, checkSession, true);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const target = data?.meetings.find(meeting => meeting.id === meetingId);
  const targetTeam = data?.teams.find(team => team.id === teamId);
  const due = includeDue ? data?.task.dueAt ?? null : null;
  const busy = query.checking || action.busy;
  const reviewing = preview !== null;
  const existingShareConflict = action.error instanceof TeamApiError && action.error.code === 'SHARE_ALREADY_PUBLISHED';

  useEffect(() => {
    const modal = dialog.current;
    const trigger = document.activeElement;
    modal?.showModal();
    return () => {
      modal?.close();
      if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus();
    };
  }, []);

  function submit() {
    if (!data || !target || !targetTeam || busy || error || existingShareConflict) return;
    if (!preview) {
      setPreview({ sourceTaskId: taskId, shareDueAt: includeDue, expectedTitle: data.task.title, expectedDueAt: due });
      setNotice('');
      return;
    }
    const body = JSON.stringify([teamId, meetingId, preview]);
    if (pending.current?.body !== body) pending.current = { body, key: crypto.randomUUID() };
    const key = pending.current.key;
    void action.run(async signal => {
      try {
        const published = await shareTask(teamId, meetingId, accountId, preview, key, signal);
        if (signal.aborted) return;
        setSaved(true);
        setNotice(`‘${published.title}’의 공개본을 회차에서 확인할 수 있어요.`);
      } catch (error) {
        if (error instanceof TeamApiError && error.code === 'SHARE_ALREADY_PUBLISHED') throw error;
        if (!signal.aborted && error instanceof TeamApiError && [404, 409].includes(error.status)) {
          setPreview(null);
          setMeetingId(''); setIncludeDue(false);
          if (error.status === 404) setTeamId('');
          setNotice(error.status === 409 ? '공유할 내용이 바뀌었어요. 다시 확인해 주세요.' : '팀이나 회차가 바뀌었어요. 다시 선택해 주세요.');
          query.reload();
        } else {
          throw error;
        }
      }
    });
  }

  return <dialog className="team-dialog planner-editor" ref={dialog} aria-labelledby="share-task-heading"
    onCancel={event => { event.preventDefault(); if (!action.busy) onClose(); }}>
    <h2 id="share-task-heading">{saved ? '할 일 공유 완료' : reviewing ? '공유 내용 확인' : '할 일 공유'}</h2>
    {notice && <p role="status">{notice}</p>}
    {saved ? <div className="team-actions">
      <a className="team-primary" href={meetingPath(teamId, meetingId)} onClick={onClose}>공유한 회차 열기</a>
      <button className="team-secondary" type="button" onClick={onClose}>닫기</button>
    </div> : <form className="planner-form" onSubmit={event => { event.preventDefault(); submit(); }}>
      {query.loading && <p role="status">팀과 회차를 불러오고 있어요.</p>}
      {error != null && <div><p className="team-error" role="alert">팀이나 할 일을 불러오지 못했어요.</p>
        <button className="team-secondary" type="button" onClick={query.reload}>다시 불러오기</button></div>}
      {data && !error && (reviewing ? <section aria-label="팀에 공개할 내용">
        <p>{targetTeam?.name} · {target?.title}</p>
        {target && <p className="team-meta">{target.startsAt || target.completedAt
          ? <>{target.startsAt ? '시작' : '마무리'} {toInputTime(target.startsAt || target.completedAt).replace('T', ' ')} · 서울</>
          : meetingStatus[target.status]}</p>}
        <p><strong>{preview.expectedTitle}</strong></p>
        <p>{preview.expectedDueAt ? <>공개 기한 <SeoulDate value={preview.expectedDueAt} /></> : '기한 공개 안 함'}</p>
        <p>개인 메모와 완료 상태는 공개하지 않아요. 원본을 수정해도 공유한 내용은 그대로예요.</p>
        <p>공유한 사람만 회차의 ‘공유된 할 일’에서 철회할 수 있어요.</p>
      </section> : <>
        <label htmlFor="share-team">공유할 팀</label>
        <select id="share-team" value={teamId} disabled={busy} onChange={event => {
          setTeamId(event.target.value); setMeetingId(''); setIncludeDue(false); setNotice(''); action.setError(null);
        }}><option value="">팀 선택</option>{data.teams.map(team => <option key={team.id} value={team.id}>{team.name}</option>)}</select>
        <label htmlFor="share-meeting">공유할 회차</label>
        <select id="share-meeting" value={meetingId} disabled={busy || !data.meetings.length}
          onChange={event => { setMeetingId(event.target.value); setIncludeDue(false); setNotice(''); action.setError(null); }}>
          <option value="">회차 선택 (서울 기준)</option>{data.meetings.map(meeting => <option key={meeting.id} value={meeting.id}>
            {meetingLabel(meeting)}</option>)}
        </select>
        {!data.teams.length && <p>참여 중인 팀이 없어요.</p>}
        {!!teamId && !busy && !data.meetings.length && <p>이 팀에 공유할 회차가 없어요.</p>}
        {!!data.task.dueAt && <label className="today-check"><input type="checkbox" checked={includeDue}
          disabled={busy || !target} onChange={event => setIncludeDue(event.target.checked)} />기한도 공유</label>}
      </>)}
      {existingShareConflict ? <div>
        <p className="team-error" role="alert">이 회차에 다른 제목이나 기한으로 이미 공유했어요. 기존 공개본을 철회한 뒤 다시 공유해 주세요.</p>
        <a className="team-text-link" href={meetingPath(teamId, meetingId)} onClick={onClose}>기존 공개본 열기</a>
      </div> : action.error != null && <p className="team-error" role="alert">{teamErrorMessage(action.error)}</p>}
      <div className="team-actions">
        <button className="team-primary" disabled={busy || !target || !targetTeam || !!error || existingShareConflict}>
          {reviewing ? '공유 확정' : '공개 내용 미리 보기'}</button>
        <button className="team-secondary" type="button" disabled={action.busy} onClick={() => {
          if (reviewing) { setPreview(null); action.setError(null); } else onClose();
        }}>{reviewing ? '다시 선택' : '닫기'}</button>
      </div>
    </form>}
  </dialog>;
}
