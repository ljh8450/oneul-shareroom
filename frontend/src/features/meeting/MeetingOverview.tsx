import { Welcome } from '../account/RoleHelp';
import { useCallback, useEffect, useRef, useState } from 'react';
import { createMeeting, getMeeting, getMeetings, getMaterials, hasErrorStatus, isOpenMeeting, revokeMaterial } from './meetingApi';
import type { TeamDetail } from '../team/teamApi';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { emptyMeeting, MeetingBadge, MeetingFields, meetingWrite, PreparationList } from './MeetingFields';
import { MaterialsPanel } from './MeetingMaterials';
import { TaskFiles } from './AttachmentPanel';
import { meetingPath, navigateTo } from '../../teamEntry';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

import type { useMobileViews } from '../../shared/ui/useMobileViews';

export function MeetingOverview({ views, data, accountId, active, checkSession, reloadTeam }: {
  views: ReturnType<typeof useMobileViews>; data: TeamDetail; accountId: string; active: boolean; checkSession: () => void; reloadTeam: () => void;
}) {
  const teamId = data.team.id;
  const leader = data.team.role === 'LEADER';
  const read = useCallback(async (signal: AbortSignal) => {
    const [meetings, catalog] = await Promise.all([getMeetings(teamId, signal), getMaterials(teamId, signal)]);
    const loaded = meetings.current ? await getMeeting(teamId, meetings.current.id, signal) : null;
    return { current: loaded && isOpenMeeting(loaded.meeting) ? loaded : null, recent: meetings.recent, catalog: catalog.items };
  }, [teamId]);
  const { result, checking, update, reload } = useTeamQuery(read, active, checkSession);
  const action = useTeamAction(checkSession);
  const [creating, setCreating] = useState(false);
  const [allPreparationsFor, setAllPreparationsFor] = useState<string>();
  const [showHistory, setShowHistory] = useState(false);
  const [draft, setDraft] = useState(emptyMeeting);
  const createTrigger = useRef<HTMLButtonElement>(null);
  const inaccessible = result.kind === 'error' && hasErrorStatus(result.error, 404);
  useEffect(() => {
    if (inaccessible) reloadTeam();
  }, [inaccessible, reloadTeam]);

  if (inaccessible) return null;
  if (result.kind === 'loading') return <section className="team-card meeting-overview" {...views.panel('회차', '지난 회차', '자료')}>
    <h2>회차와 자료</h2><p role="status">회차와 자료를 불러오고 있어요.</p>
  </section>;
  if (result.kind === 'error') return <section className="team-card meeting-overview" {...views.panel('회차', '지난 회차', '자료')}>
    <h2>회차와 자료</h2><RequestError error={result.error} />
    <button className="team-secondary" type="button" onClick={reload}>회차 다시 불러오기</button>
  </section>;

  const { current, recent, catalog } = result.data;
  const showPreparations = current?.meeting.id === allPreparationsFor;
  const createLabel = recent.length ? '새 회차 만들기' : '첫 회차 만들기';
  function close() {
    setCreating(false);
    action.setError(null);
    requestAnimationFrame(() => createTrigger.current?.focus());
  }

  return <div className="meeting-overview" {...views.panel('회차', '지난 회차', '자료')}>
    {!leader && <Welcome role="member" teamId={teamId} />}
    <div className="meeting-home-grid" {...views.panel('회차', '지난 회차')}>
      <section className="team-card meeting-hero" {...views.panel('회차')} aria-labelledby="current-meeting">
        <div className="meeting-section-heading">
          <h2 id="current-meeting">현재 회차</h2>
          {current && <MeetingBadge meeting={current.meeting} />}
        </div>
        {current ? <>
          <h3 className="meeting-hero-title">{current.meeting.title}</h3>
          {current.meeting.startsAt && <p><SeoulDate value={current.meeting.startsAt} /></p>}
          <div className="team-actions">
            <a className="team-primary" href={meetingPath(teamId, current.meeting.id)}>회차 상세</a>
          </div>
          <div className="meeting-hero-preparations" data-preview={!showPreparations || undefined}>
            <div className="meeting-section-heading">
              <h3>이번 회차 준비</h3>
              {current.preparations.length > 4 && <button className="team-text-button" type="button"
                aria-expanded={showPreparations} onClick={() => setAllPreparationsFor(showPreparations ? undefined : current.meeting.id)}>
                {showPreparations ? '접기' : '전체 ' + current.preparations.length + '개 보기'}
              </button>}
            </div>
            <PreparationList items={current.preparations} members={data.members} accountId={accountId}
              renderAction={item => <TaskFiles key={item.version} title={item.title} teamId={teamId}
                target={{ meetingId: current.meeting.id, preparationId: item.id }} accountId={accountId}
                verified={active && !checking} pageChecking={checking} checkSession={checkSession} />} />
          </div>
        </> : <>
          <p>열린 회차가 없어요.</p>
          {leader && !creating && <div className="team-actions">
            <button className="team-primary" type="button" ref={createTrigger}
              onClick={() => setCreating(true)}>{createLabel}</button>
            {data.members.length === 1 && <button className="team-secondary" type="button"
              onClick={() => views.goTo('초대')}>멤버 초대</button>}
          </div>}
        </>}
        {leader && creating && !current && <form className="meeting-editor" aria-label={createLabel} onSubmit={event => {
          event.preventDefault();
          void action.run(async signal => {
            try {
              const meeting = await createMeeting(teamId, accountId, meetingWrite(draft), signal);
              if (!signal.aborted) navigateTo(meetingPath(teamId, meeting.id), { guide: recent.length ? undefined : 'leader' });
            } catch (error) {
              if (!signal.aborted && hasErrorStatus(error, 403, 404)) reloadTeam();
              throw error;
            }
          });
        }}>
          <fieldset className="meeting-plain" disabled={action.busy}>
            <MeetingFields draft={draft} onChange={setDraft} members={data.members} titleLabel="회차 제목" focusTitle />
            <div className="team-actions">
              <button className="team-primary">{action.busy ? '저장 중' : '회차 생성'}</button>
              <button className="team-secondary" type="button" onClick={close}>닫기</button>
            </div>
          </fieldset>
          <RequestError error={action.error} />
          {action.error != null && <button className="team-text-button" type="button" disabled={action.busy}
            onClick={() => void action.run(async signal => {
              const fresh = await read(signal);
              if (signal.aborted) return;
              if (fresh.current) navigateTo(meetingPath(teamId, fresh.current.meeting.id));
              else update(() => fresh);
            })}>저장 결과 확인</button>}
        </form>}
      </section>
      <section className="team-card" {...views.panel('지난 회차')} aria-labelledby="recent-meetings">
        <div className="meeting-section-heading">
          <h2 id="recent-meetings">지난 회차</h2>
          {recent.length > 4 && <button className="team-text-button" type="button"
            aria-expanded={showHistory} onClick={() => setShowHistory(!showHistory)}>
            {showHistory ? '접기' : '전체 ' + recent.length + '개 보기'}
          </button>}
        </div>
        {recent.length ? <ul className="team-rows">
          {(showHistory ? recent : recent.slice(0, 4)).map(meeting => <li key={meeting.id}>
            <a className="team-row team-row-link" href={meetingPath(teamId, meeting.id)}>
              <strong>{meeting.title}
                {meeting.startsAt ? <small><SeoulDate value={meeting.startsAt} /></small>
                  : meeting.completedAt && <small>마무리 <SeoulDate value={meeting.completedAt} /></small>}
              </strong>
              <MeetingBadge meeting={meeting} />
            </a>
          </li>)}
        </ul> : <p>마무리되거나 취소된 회차가 여기에 표시돼요.</p>}
      </section>
    </div>
    <div className="view-panel" {...views.panel('자료')}>
      <MaterialsPanel title="팀 자료" teamId={teamId} accountId={accountId} items={catalog}
        openFiles={() => views.goTo('팀 파일')}
        canConfirm={active && !checking} checkSession={checkSession}
        revoke={leader ? async (id, signal) => {
          try {
            await revokeMaterial(teamId, id, accountId, signal);
            if (!signal.aborted) update(previous => ({ ...previous, catalog: previous.catalog.filter(material => material.id !== id) }));
          } catch (error) {
            if (!signal.aborted && hasErrorStatus(error, 403, 404)) reloadTeam();
            throw error;
          }
        } : undefined} />
    </div>
  </div>;
}
