import { OnFirstView, useMobileViews } from '../../shared/ui/useMobileViews';
import { ChatButton } from '../chat/Chat';
import { Welcome } from '../account/RoleHelp';
import { AiPanel } from '../ai/AiPanel';
import { lazy, Suspense, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { ConsentStream } from './live/consentStream';
import type { DeviceKind } from '../push/devicePush';
import { meetingStatus, cancelMeeting, getMaterials, getMeeting, hasErrorStatus, isOpenMeeting, isUncertainWrite, revokeMaterial, updateSchedule } from './meetingApi';
import type { Material, Meeting, MeetingDetail } from './meetingApi';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { fromInputTime, SeoulDate, toInputTime } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { PageHeading } from '../../shared/ui/PageHeading';
import { MeetingBadge, PreparationList, ScheduleFields } from './MeetingFields';
import { MaterialEditor, MaterialsPanel } from './MeetingMaterials';
import { MeetingFinalization } from './MeetingFinalization';
import { MeetingReminder } from '../push/MeetingReminder';
import { MeetingPreparationEditor } from './MeetingPreparationEditor';
import { MeetingPreparationChanges } from './MeetingPreparationChanges';
import { MeetingAttendance, MeetingAvailability } from './MeetingCoordination';
import { MeetingMinutes } from './MeetingMinutes';
import { AttachmentPanel, TaskFiles } from './AttachmentPanel';
import { useFileEntry } from './useFileEntry';
import { MeetingTemplates } from './TeamTemplates';
import { LiveMeeting } from './live/LiveMeeting';
import { getTeam } from '../team/teamApi';
import type { TeamDetail } from '../team/teamApi';
import { meetingPath, minutesFragment, navigateTo, teamPath } from '../../teamEntry';
import { capturePreparation } from '../today/todayApi';
import { WorkspaceRefresh, usePageQuery, useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { getShares, revokeTaskShare } from '../today/taskShareApi';
import type { SharedTask } from '../today/taskShareApi';
import { SharedTaskList } from '../today/SharedTaskList';
import { NoticeComposer } from '../notice/NoticeComposer';

const MeetingDraftPanel = lazy(() => import('./MeetingDraftPanel').then(module => ({ default: module.MeetingDraftPanel })));

function NextMeeting({ teamId, id, checkSession }: {
  teamId: string; id: string; checkSession: () => void;
}) {
  const read = useCallback(async (signal: AbortSignal) =>
    (await getMeeting(teamId, id, signal)).meeting, [teamId, id]);
  const { result, checking, reload } = useTeamQuery(read, true, checkSession);
  if (checking || result.kind === 'loading') return <span role="status">다음 회차 확인 중…</span>;
  if (result.kind === 'error') return <div>
    <p role="alert">{hasErrorStatus(result.error, 403, 404)
      ? '다음 회차에 접근할 수 없어요.' : '다음 회차 일정을 불러오지 못했어요.'}</p>
    <button type="button" className="team-secondary" onClick={reload}>다음 회차 다시 확인</button>
  </div>;

  const next = result.data;
  return <div className="team-actions">
    <div id="next-meeting-info">
      <strong>{next.title}</strong>
      <p className="team-meta">
        {meetingStatus[next.status]}
        {next.startsAt && next.status !== 'CANCELED' && <> · <SeoulDate value={next.startsAt} /></>}
      </p>
    </div>
    <a className="team-primary" href={meetingPath(teamId, id)} aria-describedby="next-meeting-info">다음 회차 보기</a>
  </div>;
}

type PageData = { team: TeamDetail; detail: MeetingDetail; carryForwardMaterials: Material[]; sharedTasks: SharedTask[] };

export function MeetingPage({ teamId, meetingId, accountId, finalize, device, active, checkSession }: {
  teamId: string; meetingId: string; accountId: string; finalize: boolean; active: boolean; checkSession: () => void;
  device: DeviceKind;
}) {
  const read = useCallback(async (signal: AbortSignal): Promise<PageData> => {
    const [team, detail, shares] = await Promise.all([getTeam(teamId, signal), getMeeting(teamId, meetingId, signal),
      finalize ? Promise.resolve({ items: [] }) : getShares(teamId, meetingId, signal)]);
    if (!finalize || team.team.role !== 'LEADER') return { team, detail, carryForwardMaterials: [], sharedTasks: shares.items };

    const { items } = await getMaterials(teamId, signal);
    const currentMaterialIds = new Set(detail.materials.map(material => material.id));
    const carryForwardMaterials = [...detail.materials, ...items.filter(material => !currentMaterialIds.has(material.id))];
    return { team, detail, carryForwardMaterials, sharedTasks: shares.items };
  }, [teamId, meetingId, finalize]);
  const { result, checking, loading, update, reload } = usePageQuery(read, active, checkSession, true);
  const [unavailable, setUnavailable] = useState(false);

  async function refresh(signal: AbortSignal) {
    try {
      const data = await read(signal);
      if (!signal.aborted) update(() => data);
      return data.detail.meeting;
    } catch (error) {
      if (!signal.aborted && hasErrorStatus(error, 403, 404)) setUnavailable(true);
      throw error;
    }
  }

  async function recheck(error: unknown, signal: AbortSignal) {
    if (!signal.aborted && hasErrorStatus(error, 403, 404)) await refresh(signal).catch(() => {});
  }

  if (unavailable || (result.kind === 'error' && hasErrorStatus(result.error, 404))) {
    return <section className="team-card">
      <PageHeading>회차를 열 수 없어요</PageHeading>
      <p>현재 계정의 팀 접근 권한과 회차 주소를 확인해 주세요.</p>
      <a className="team-secondary" href="/teams">팀 목록으로</a>
    </section>;
  }
  if (result.kind === 'loading' || (checking && result.kind === 'error')) return <p role="status">회차를 불러오고 있어요.</p>;
  if (result.kind === 'error') return <section className="team-card">
    <PageHeading>회차를 불러오지 못했어요</PageHeading>
    <RequestError error={result.error} />
    <button className="team-secondary" type="button" onClick={reload}>다시 시도</button>
  </section>;

  const { data: { team, detail, carryForwardMaterials }, refreshFailure } = result;
  const leader = team.team.role === 'LEADER';
  const visible = active && !loading && !refreshFailure;
  const verified = visible && !checking;
  return <>
    {loading ? <p role="status">회차를 확인하고 있어요.</p> : !checking && refreshFailure && <section className="team-card">
      <PageHeading>회차를 다시 불러오지 못했어요</PageHeading>
      <RequestError error={refreshFailure.error} />
      <button className="team-secondary" type="button" onClick={reload}>다시 시도</button>
    </section>}
    <div hidden={!visible}>
      {finalize ? leader
        ? <MeetingFinalization meeting={detail.meeting} preparations={detail.preparations} materials={carryForwardMaterials}
          members={team.members} accountId={accountId}
          checkSession={checkSession} refresh={refresh} recheck={recheck} />
        : <section className="team-card">
          <PageHeading>팀장만 회차를 마무리할 수 있어요</PageHeading>
          <a className="team-secondary" href={meetingPath(teamId, meetingId)}>회차 상세로</a>
        </section>
        : <MeetingRecord data={result.data} accountId={accountId} device={device} visible={visible} verified={verified} checking={checking} checkSession={checkSession} refresh={refresh}
          recheck={recheck} updateDetail={change => update(previous => ({ ...previous, detail: change(previous.detail) }))}
          removeShare={id => update(previous => ({ ...previous, sharedTasks: previous.sharedTasks.filter(item => item.id !== id) }))} />}
    </div>
  </>;
}

function MeetingRecord({ data, accountId, device, visible, verified, checking, checkSession, refresh, recheck, updateDetail, removeShare }: {
  checking: boolean;
  visible: boolean;
  data: PageData; accountId: string; device: DeviceKind; verified: boolean; checkSession: () => void;
  refresh: (signal: AbortSignal) => Promise<Meeting>;
  recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
  updateDetail: (change: (detail: MeetingDetail) => MeetingDetail) => void;
  removeShare: (id: string) => void;
}) {
  const { team, detail } = data;
  const { meeting, materials, preparations } = detail;
  const { id, teamId } = meeting;
  const leader = team.team.role === 'LEADER';
  const open = isOpenMeeting(meeting);
  const canAddMaterial = open || (leader && meeting.status === 'COMPLETED');
  const myMembership = team.members.find(member => member.accountId === accountId);
  const {workspaceRevision} = useContext(WorkspaceRefresh);
  const consentStream = useMemo(() => new ConsentStream(),
    [accountId, teamId, id, myMembership?.membershipId, workspaceRevision, checkSession]);
  const fileEntry = useFileEntry(accountId, teamId, id, myMembership?.membershipId);
  const [chatOpen, setChatOpen] = useState(location.hash === '#meeting-chat');
  const [scheduleEdit, setScheduleEdit] = useState<{ candidate: string | null } | null>(null);
  const [coordinationRevision, setCoordinationRevision] = useState(0);
  const [cancelVersion, setCancelVersion] = useState<number | null>(null);
  const [notice, setNotice] = useState('');
  const trigger = useRef<HTMLButtonElement>(null);
  const scheduleOrigin = useRef<HTMLButtonElement | null>(null);
  const preparationHeading = useRef<HTMLHeadingElement>(null);
  const draftPanel = useRef<HTMLDivElement>(null);
  const action = useTeamAction(checkSession);
  const currentPath = meetingPath(teamId, id);
  const fragment = window.location.hash;
  const available = meeting.status !== 'CANCELED';
  const views = useMobileViews(fragment.startsWith('#preparation') ? '준비'
    : available && minutesFragment.test(fragment) ? '회의록'
    : myMembership && /^#(meeting-feedback|agenda-)/.test(fragment) ? '피드백'
    : myMembership && /^#(live-stage|meeting-|agenda-)/.test(fragment) ? '실시간'
    : '일정', fragment + meeting.status);
  const openedPreparationList = useRef(false);
  useEffect(() => {
    if (fragment !== '#preparations') openedPreparationList.current = false;
    else if (verified && !openedPreparationList.current) {
      openedPreparationList.current = true;
      preparationHeading.current?.focus();
      preparationHeading.current?.scrollIntoView({ block: 'start' });
    }
  }, [fragment, verified]);
  useEffect(() => {
    if (verified && fragment.startsWith('#preparation-')) document.getElementById(fragment.slice(1))?.focus();
  }, [fragment, verified]);

  function apply(updated: Meeting) {
    updateDetail(previous => ({ ...previous, meeting: updated, preparations: previous.preparations.map(item => ({
      ...item, dueAt: item.dueKind === 'FIXED' ? item.dueAt : updated.status === 'CANCELED' ? null : updated.startsAt,
    })) }));
  }

  function closeEditor() {
    setScheduleEdit(null);
    requestAnimationFrame(() => {
      if (scheduleOrigin.current?.isConnected) scheduleOrigin.current.focus();
      else trigger.current?.focus();
    });
  }

  function openEditor(candidate: string | null, button: HTMLButtonElement) {
    scheduleOrigin.current = button;
    setScheduleEdit({ candidate });
  }

  const coordination = { teamId, meetingId: id, members: team.members, accountId, verified, checkSession, recheck,
    dataRevision: coordinationRevision };

  async function captureItem(preparationId: string, signal: AbortSignal) {
    try {
      const task = await capturePreparation(teamId, id, preparationId, accountId, signal);
      if (!signal.aborted) navigateTo('/today#task-' + encodeURIComponent(task.id));
    } catch (error) {
      if (!signal.aborted && hasErrorStatus(error, 409)) {
        setNotice('회차가 종료되어 준비를 새로 담을 수 없어요.');
        await refresh(signal).catch(() => {});
      } else {
        await recheck(error, signal);
      }
      throw error;
    }
  }

  return <>
    <a className="team-text-link team-back" href={teamPath(teamId)}>‹ {team.team.name}</a>
    <div className="team-page-heading chat-heading">
      <div className="chat-heading-title">
        <PageHeading>{meeting.title}</PageHeading>
        <MeetingBadge meeting={meeting} />
      </div>
      {myMembership && <ChatButton label="통화 채팅" open={() => setChatOpen(true)}/>}
    </div>
    {views.navigation('회차 보기', [
      ['일정', ['일정', ...(open && myMembership ? ['시간 조율'] : []), ...(leader ? ['공지'] : [])]],
      ['준비', ['준비', '공유 할 일']],
      ['자료', ['자료', '첨부', '양식']],
      ['실시간', myMembership ? ['실시간', '피드백'] : []],
      ['기록', [...(available ? ['회의록', '출석'] : []), ...(myMembership ? ['초안'] : []),
        ...(available && myMembership ? ['AI'] : [])]],
    ], { shortcuts: true })}
    {views.current !== '실시간' && <button type="button" className="team-primary return-call" onClick={() => {
      views.select('실시간');
      requestAnimationFrame(() => document.querySelector('[data-call-active]')?.scrollIntoView({ block: 'center' }));
    }}>통화 중 · 통화로 돌아가기</button>}
    {leader && open && <Welcome role="leader" teamId={teamId} />}
    {notice && <p className="team-message" role="status">{notice}</p>}
    <div className="meeting-home-grid" {...views.panel('일정','준비','시간 조율','공지')}>
      <section className="team-card meeting-hero" {...views.panel('일정','시간 조율','공지')} aria-label="회차 일정">
        <div className="view-panel" {...views.panel('일정')}>
          <h2>회차 일정</h2>
          {meeting.startsAt ? <p><SeoulDate value={meeting.startsAt} /></p>
            : meeting.status !== 'UNSCHEDULED' && <p>확정된 시작 시각이 없어요.</p>}
          {open && meeting.callUrl ? <a className="team-primary" href={meeting.callUrl} target="_blank" rel="noopener noreferrer">
            외부 회의 열기 ↗
          </a> : open && <p>외부 회의 링크가 아직 없어요.</p>}
          {leader && open && <div className="team-actions schedule-actions">
            {!scheduleEdit && <button className="team-secondary" type="button" ref={trigger} onClick={event => openEditor(null, event.currentTarget)}>
              {meeting.status === 'UNSCHEDULED' ? '일정 확정' : '일정 편집'}
            </button>}
            <a className="team-primary" href={currentPath + '/finalize'}>회차 마무리</a>
            <button className="team-text-button team-danger-text" type="button" onClick={() => {
              action.setError(null);
              setCancelVersion(meeting.version);
            }}>회차 취소</button>
          </div>}
        </div>
        {scheduleEdit && leader && open && <ScheduleEditor candidate={scheduleEdit.candidate}
          meeting={meeting} accountId={accountId} checkSession={checkSession}
          refresh={refresh} recheck={recheck} close={closeEditor} onSaved={updated => {
            apply(updated);
            setNotice(updated.startsAt ? '회차 일정을 저장했어요.' : '회차를 일정 미정으로 저장했어요.');
            closeEditor();
          }} />}
        <div className="view-panel" {...views.panel('일정')}>
          <MeetingReminder meeting={meeting} accountId={accountId} enabled={detail.reminderEnabled}
            device={device} verified={verified} checkSession={checkSession} recheck={async (error, signal) => {
              if (hasErrorStatus(error, 409)) await refresh(signal).catch(() => {});
              else await recheck(error, signal);
            }}
            onSaved={reminderEnabled => updateDetail(previous => ({ ...previous, reminderEnabled }))} />
        </div>
        <div className="view-panel" {...views.panel('공지')}>
          {leader && <div className="meeting-fields">
            <NoticeComposer teamId={teamId} meetingId={id} accountId={accountId} members={team.members}
              verified={verified} checkSession={checkSession} />
            <a className="team-text-link" href={teamPath(teamId) + '#team-notices'}>팀 공지 내역</a>
          </div>}
        </div>
        <div className="view-panel" {...views.panel('시간 조율')}>
          {open && myMembership && <MeetingAvailability {...coordination} membershipId={myMembership.membershipId}
            selectCandidate={leader ? openEditor : undefined} scheduleEditing={scheduleEdit !== null} />}
        </div>
        <div className="view-panel" {...views.panel('일정')}>
          {meeting.summary && <div className="meeting-summary-block">
            <h2>마무리 기록</h2><p className="meeting-summary">{meeting.summary}</p>
            {meeting.completedAt && <p className="team-meta"><SeoulDate value={meeting.completedAt} /></p>}
          </div>}
          {(meeting.previousMeetingId || meeting.nextMeetingId) && <div className="team-actions">
            {meeting.previousMeetingId && <a className="team-text-link" href={meetingPath(teamId, meeting.previousMeetingId)}>이전 회차 보기</a>}
            {verified && meeting.nextMeetingId && <NextMeeting key={teamId + meeting.nextMeetingId + ':' + coordinationRevision}
              teamId={teamId} id={meeting.nextMeetingId} checkSession={checkSession} />}
          </div>}
        </div>
      </section>
      <section className="team-card" {...views.panel('준비')} aria-label="회차 준비">
        <h2 id="preparations" ref={preparationHeading} tabIndex={-1}>회차 준비</h2>
        {leader && <MeetingPreparationEditor meeting={meeting} members={team.members} accountId={accountId}
          verified={verified} checkSession={checkSession} refresh={refresh}
          onSaved={saved => {
            updateDetail(previous => ({ ...previous, preparations: previous.preparations.some(item => item.id === saved.id)
              ? previous.preparations.map(item => item.id === saved.id ? saved : item)
              : [...previous.preparations, saved] }));
            setNotice('준비를 추가했어요.');
          }}
          onAccessDenied={() => setNotice('현재 계정으로는 준비를 추가할 수 없어요.')} />}
        <PreparationList items={preparations} members={team.members} accountId={accountId} renderAction={item => <>
          <TaskFiles key={meeting.status + ':' + item.version} title={item.title} teamId={teamId}
            target={{ meetingId: id, preparationId: item.id }} pageChecking={checking} {...{ accountId, verified, checkSession }} />
          {open && myMembership && (item.assigneeMembershipId === null || item.assigneeMembershipId === myMembership.membershipId)
            ? <CaptureButton preparationId={item.id} checkSession={checkSession}
              capture={signal => captureItem(item.id, signal)} /> : null}
          {open && leader && <MeetingPreparationChanges item={item} meeting={meeting} members={team.members}
            accountId={accountId} verified={verified} checkSession={checkSession} refresh={refresh} recheck={recheck}
            onSaved={saved => {
              updateDetail(previous => ({ ...previous, preparations: previous.preparations.map(value => value.id === saved.id ? saved : value) }));
              setNotice('준비를 수정했어요.');
            }} onRevoked={revokedId => {
              updateDetail(previous => ({ ...previous, preparations: previous.preparations.filter(value => value.id !== revokedId) }));
              setNotice('준비를 철회했어요.');
              requestAnimationFrame(() => preparationHeading.current?.focus());
            }} />}
        </>} />
      </section>
    </div>
    {meeting.status !== 'CANCELED' && <div className="meeting-home-grid meeting-coordination-grid" {...views.panel('출석', '회의록')}>
      <div className="view-panel" {...views.panel('출석')}>
        <MeetingAttendance key={'attendance-' + leader} {...coordination} leader={leader}
          onSaved={() => setCoordinationRevision(value => value + 1)} />
      </div>
      <div className="view-panel" {...views.panel('회의록')}>
        <MeetingMinutes key={'minutes-' + leader} meeting={meeting} accountId={accountId} leader={leader} members={team.members}
          verified={verified} checkSession={checkSession} recheck={recheck} dataRevision={coordinationRevision}
          linkedId={minutesFragment.exec(fragment)?.[1] ?? null} />
      </div>
    </div>}
    <div className="view-panel" {...views.panel('AI')}>
        {verified && myMembership && meeting.status !== 'CANCELED' && <AiPanel consentStream={consentStream} fileEntry={fileEntry.read} selectedView={views.current === 'AI'} key={accountId+id} accountId={accountId} teamId={teamId} meetingId={id} memberId={myMembership.membershipId} previousMeetingId={meeting.previousMeetingId} leader={leader} materials={materials}
        openExamples={() => {
          views.select('초안');
          requestAnimationFrame(() => {
            const heading = draftPanel.current?.querySelector('h2');
            heading?.focus({ preventScroll: true });
            heading?.scrollIntoView({ block: 'center' });
          });
        }} onApplied={()=>setCoordinationRevision(v=>v+1)}/>}
    </div>
    <div ref={draftPanel} className="view-panel" {...views.panel('초안')}>
      {myMembership && <Suspense fallback={<p role="status">회의 준비 문서를 여는 중…</p>}>
        <MeetingDraftPanel key={coordinationRevision} teamId={teamId} meetingId={id} accountId={accountId}
          membershipId={myMembership.membershipId} verified={verified} checkSession={checkSession}
          canWrite={meeting.status !== 'CANCELED'} linkedMaterials={materials} />
      </Suspense>}
    </div>
    <div className="view-panel" {...views.panel('실시간', '피드백')}>
      {myMembership && <LiveMeeting consentStream={consentStream} chatOpen={chatOpen && visible} setChatOpen={setChatOpen} openFiles={() => {
        setChatOpen(false);
        views.select('첨부');
        requestAnimationFrame(() => matchMedia('(max-width:640px)').matches ? window.scrollTo(0,0) : document.getElementById('room-files')?.scrollIntoView({ block:'center' }));
      }} mobileView={views.current} teamId={teamId} meetingId={id} accountId={accountId} membershipId={myMembership.membershipId}
        meeting={meeting} members={team.members} materials={materials} leader={leader} verified={verified}
        checkSession={checkSession} recheck={recheck} />}
    </div>
    <div className="meeting-command-row" {...views.panel('자료', '일정')}>
      <div className="view-panel" {...views.panel('자료')}>
        {canAddMaterial && <MaterialEditor teamId={teamId} meetingId={id} accountId={accountId} checkSession={checkSession}
          recheck={recheck} onSaved={material => {
            updateDetail(previous => ({ ...previous, materials: previous.materials.some(item => item.id === material.id)
              ? previous.materials : [...previous.materials, material] }));
            setCoordinationRevision(value => value + 1);
            setNotice('원문 링크를 등록했어요.');
          }} />}
      </div>
      <button className="team-secondary" disabled={action.busy} type="button"
        onClick={() => void action.run(async signal => {
          await refresh(signal);
          if (!signal.aborted) setCoordinationRevision(value => value + 1);
        })}>회차 새로고침</button>
    </div>
    {cancelVersion === null && <RequestError error={action.error} />}
    <div className="view-panel" {...views.panel('공유 할 일')}>
      <SharedTaskList items={data.sharedTasks} membershipId={myMembership?.membershipId} enabled={verified} checkSession={checkSession}
        onRevoke={async (shareId, signal) => {
          try {
            await revokeTaskShare(teamId, id, shareId, accountId, signal);
            if (!signal.aborted) { removeShare(shareId); setNotice('할 일 공유를 철회했어요.'); }
          } catch (error) {
            await recheck(error, signal);
            throw error;
          }
        }} />
    </div>
    <div className="view-panel" {...views.panel('양식')}>
      <OnFirstView key={id} selected={views.current === '양식'}>
        <MeetingTemplates teamId={teamId} meetingId={id} accountId={accountId} verified={verified} checkSession={checkSession}
          canSelect={leader && meeting.status !== 'CANCELED'} canUpload={canAddMaterial} />
      </OnFirstView>
    </div>
      <div id="room-files" className="view-panel" {...views.panel('첨부')}>
        {myMembership && <button type="button" className="team-text-button"
          onClick={() => setChatOpen(true)}>통화 채팅으로</button>}
        <AttachmentPanel fileEntry={fileEntry} revision={views.current === '첨부' ? 1 : 0} context={{ kind: 'meeting', teamId, meetingId: id, canUpload: canAddMaterial,
        canSelect: leader && meeting.status !== 'CANCELED' }} accountId={accountId} verified={verified} pageChecking={checking} checkSession={checkSession} />
      </div>
    <div className="view-panel" {...views.panel('자료')}>
      <MaterialsPanel title="회차 자료" teamId={teamId} meetingId={id} accountId={accountId} items={materials}
        canConfirm={verified} checkSession={checkSession}
        revoke={leader ? async (materialId, signal) => {
          try {
            await revokeMaterial(teamId, materialId, accountId, signal);
            if (!signal.aborted) {
              updateDetail(previous => ({ ...previous, materials: previous.materials.filter(item => item.id !== materialId) }));
              setCoordinationRevision(value => value + 1);
              setNotice('자료의 공개를 철회했어요.');
            }
          } catch (error) {
            await recheck(error, signal);
            throw error;
          }
        } : undefined} />
    </div>
    {verified && meeting.nextMeetingId && <div className="team-actions">
      <a className="team-secondary" href={meetingPath(teamId, meeting.nextMeetingId) + '#preparations'}>다음 회차 준비로 이동</a>
    </div>}
    {verified && cancelVersion !== null && leader && open && <ConfirmationDialog title="이 회차를 취소할까요?"
      description="현재 회차 목록에서 빠지고 지난 회차에서 취소 상태로 볼 수 있어요."
      button="회차 취소" busy={action.busy} error={action.error} close={() => setCancelVersion(null)} confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          try {
            const updated = await cancelMeeting(teamId, id, accountId, cancelVersion, signal);
            if (signal.aborted) return;
            apply(updated);
            setCancelVersion(null);
            setScheduleEdit(null);
            setNotice('회차를 취소했어요.');
          } catch (error) {
            await recheck(error, signal);
            if (!signal.aborted && (hasErrorStatus(error, 409) || isUncertainWrite(error))) setCancelVersion(null);
            throw error;
          }
        });
      }} />}
  </>;
}

function CaptureButton({ preparationId, checkSession, capture }: {
  preparationId: string; checkSession: () => void; capture: (signal: AbortSignal) => Promise<void>;
}) {
  const action = useTeamAction(checkSession);
  return <div className="meeting-capture">
    <button className="team-secondary" type="button" aria-describedby={'preparation-' + preparationId}
      aria-disabled={action.busy} onClick={() => void action.run(capture)}>
      {action.busy ? '담는 중' : action.error ? '다시 담기' : '내 오늘에 담기'}
    </button>
    {action.error != null && (isUncertainWrite(action.error)
      ? <p className="team-message team-error" role="alert">저장 결과를 확인하지 못했어요. 다시 담으면 저장된 할 일을 열 수 있어요.</p>
      : <RequestError error={action.error} />)}
  </div>;
}

function ScheduleEditor({ candidate, meeting, accountId, checkSession, onSaved, refresh, recheck, close }: {
  candidate: string | null;
  meeting: Meeting; accountId: string; checkSession: () => void; close: () => void;
  onSaved: (meeting: Meeting) => void; refresh: (signal: AbortSignal) => Promise<Meeting>;
  recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
}) {
  const [start, setStart] = useState(toInputTime(candidate ?? meeting.startsAt));
  const [url, setUrl] = useState(meeting.callUrl ?? '');
  const [basis, setBasis] = useState(meeting);
  const [needsCheck, setNeedsCheck] = useState(false);
  const [notice, setNotice] = useState('');
  const action = useTeamAction(checkSession);
  return <form className="meeting-editor" aria-label="일정 편집" onSubmit={event => {
    event.preventDefault();
    if (needsCheck) return;
    void action.run(async signal => {
      try {
        const updated = await updateSchedule(meeting.teamId, meeting.id, accountId, {
          startsAt: start === 'NOW' ? 'NOW' : candidate && start === toInputTime(candidate) ? candidate
            : start === toInputTime(basis.startsAt) ? basis.startsAt : fromInputTime(start),
          callUrl: url.trim() || null, expectedVersion: basis.version,
        }, signal);
        if (!signal.aborted) onSaved(updated);
      } catch (error) {
        if (!signal.aborted && (hasErrorStatus(error, 409) || isUncertainWrite(error))) setNeedsCheck(true);
        await recheck(error, signal);
        throw error;
      }
    });
  }}>
    <fieldset className="meeting-plain" disabled={action.busy}>
      <ScheduleFields start={start} url={url} focusStart onChange={(nextStart, nextUrl) => { setStart(nextStart); setUrl(nextUrl); }} />
      <div className="team-actions">
        <button className="team-primary" disabled={needsCheck}>{action.busy ? '저장 중' : '일정 저장'}</button>
        <button className="team-secondary" type="button" onClick={close}>편집 닫기</button>
      </div>
    </fieldset>
    <RequestError error={action.error} />
    {notice && <p className="team-message" role="status">{notice}</p>}
    {needsCheck && <button className="team-secondary" type="button" disabled={action.busy}
      onClick={() => void action.run(async signal => {
        const latest = await refresh(signal);
        if (signal.aborted) return;
        setBasis(latest);
        setNeedsCheck(false);
        setNotice('최신 일정을 불러왔어요. 입력한 내용을 확인한 뒤 저장하세요.');
      })}>최신 일정 확인</button>}
  </form>;
}
