import { useOpeningPanels } from '../../today/openingPanels';
import { MobileHelp } from '../../push/MobileHelp';
import { createPortal } from 'react-dom';
import { ChatDock, ChatThread } from '../../chat/Chat';
import { roomHistory } from '../../chat/roomHistory';
import { lazy, Suspense, useCallback, useEffect, useEffectEvent, useId, useMemo, useRef, useState } from 'react';
import { InviteCode } from '../../../shared/ui/InviteCode';
import { CatalogMore, CatalogStatus } from '../AttachmentPanel';
import { useCatalog } from '../../../shared/api/useCatalog';
import type { CatalogPage } from '../../../shared/api/useCatalog';
import { useQuietPoll } from '../../../shared/api/useQuietPoll';
import { withTimeout } from '../../../shared/api/session';
import { useTeamAction, useTeamQuery } from '../../../shared/api/useTeamRequests';
import { RequestError } from '../../../shared/ui/RequestError';
import { chatPath, eventPath, getAgenda, getChatSource, getDecks, getStage, getTodayStages, setChatSource, setStage } from './liveMeetingApi';
import type { Chat, Deck, Stage, StageMode } from './liveMeetingApi';
import type { ConsentStream } from './consentStream';
import { readTeamJson, TeamApiError } from '../../../shared/api/http';
import type { TeamMember } from '../../team/teamApi';
import { meetingPath } from '../../../teamEntry';
import type { Material, Meeting } from '../meetingApi';
import { MeetingFeedbackPanel } from './MeetingFeedback';
import { NoticeComposer } from '../../notice/NoticeComposer';

const modes: Record<StageMode, string> = { SLIDES: '슬라이드', DISCUSSION: '토론' };
const MeetingCallPanel = lazy(() => import('./MeetingCallPanel').then(module => ({ default: module.MeetingCallPanel })));

export type LiveAccess = {
  teamId: string; meetingId: string; accountId: string; membershipId: string; members: TeamMember[];
  leader: boolean; verified: boolean; checkSession: () => void;
};

export function TodayLiveStages({ active, checkSession }: { active: boolean; checkSession: () => void }) {
  const panel = useOpeningPanels();
  const readStages = useCallback((signal: AbortSignal) =>
    withTimeout(signal, 20_000, child => panel('stages', child, () => getTodayStages(child))), [panel]);
  const [revision, setRevision] = useState(0);
  const query = useTeamQuery(readStages, active, checkSession, true, revision);
  useQuietPoll('liveStages', active, query, setRevision, query.result.kind === 'ready' && query.result.data.items.length > 0);
  if (!active || query.result.kind !== 'ready' || query.result.refreshFailure || !query.result.data.items.length) return null;
  return <section className="team-card catalog-panel today-live-stages" aria-label="진행 중인 발표">
    <h2>진행 중인 발표</h2>
    <ul className="team-rows">
      {query.result.data.items.map(item => <li key={item.meetingId}>
        <a className="team-row team-row-link" href={meetingPath(item.teamId, item.meetingId) + '#live-stage'}>
          <strong>{item.title}</strong>
          <span className="team-meta">{item.stage.title} · {item.stage.slideIndex}/{item.stage.slideCount}장</span>
        </a>
      </li>)}
    </ul>
  </section>;
}

export function LiveMeeting({ chatOpen, setChatOpen, openFiles, mobileView, meeting, materials, recheck, consentStream, ...access }: LiveAccess & {
  consentStream: ConsentStream;
  chatOpen: boolean; setChatOpen: (value: boolean) => void;
  openFiles: () => void; mobileView: string; meeting: Meeting; materials: Material[]; recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
}) {
  const { teamId, meetingId, checkSession, verified } = access;
  const [revision, setRevision] = useState(0);
  const [chatRevision, setChatRevision] = useState(0);
  const refreshChat = useEffectEvent(() => {
    if (chatOpen) setChatRevision(value => value + 1);
  });
  const [connection, setConnection] = useState<'connecting' | 'connected' | 'retrying' | 'denied'>('connecting');
  const recheckRef = useRef(recheck);
  useEffect(() => { recheckRef.current = recheck; }, [recheck]);
  const read = useCallback(async (signal: AbortSignal) => {
    const [stage, agenda] = await Promise.all([getStage(teamId, meetingId, signal), getAgenda(teamId, meetingId, signal)]);
    return { stage, agenda: agenda.items };
  }, [teamId, meetingId]);
  const query = useTeamQuery(read, true, checkSession, true, revision);

  useEffect(() => {
    const controller = new AbortController();
    let stream: EventSource | undefined;
    let refreshTimer: number | undefined;
    let retryTimer: number | undefined;
    let consentRetry: number | undefined;
    let reconnecting = false;
    let revoked = false;
    let fullRefresh = false;
    function schedule() {
      if (refreshTimer !== undefined) return;
      refreshTimer = window.setTimeout(() => {
        refreshTimer = undefined;
        if (fullRefresh) setRevision(value => value + 1);
        else refreshChat();
        fullRefresh = false;
      }, 120);
    }
    function refresh() {
      fullRefresh = true;
      schedule();
    }
    function changed(event: MessageEvent) {
      // A chat burst should not reload slides, agenda, decks and feedback.
      // Unknown events and reconnects still reconcile all visible state.
      try {
        if (JSON.parse(event.data)?.kind === 'CHAT') { schedule(); return; }
      } catch { /* legacy event */ }
      refresh();
    }
    function disconnect() {
      consentStream.lost(revoked);
      window.clearTimeout(consentRetry);
      stream?.close();
      stream = undefined;
      if (retryTimer !== undefined) window.clearTimeout(retryTimer);
      retryTimer = undefined;
    }
    function denied() {
      revoked = true;
      disconnect();
      setConnection('denied');
      checkSession();
      void recheckRef.current(new TeamApiError(404, 'NOT_FOUND'), controller.signal);
    }
    function offline() {
      if (revoked) return;
      reconnecting = true;
      disconnect();
      setConnection('retrying');
    }
    function connect() {
      if (revoked || !navigator.onLine || stream) return;
      const source = new EventSource(eventPath(teamId, meetingId));
      stream = source;
      const current = () => stream === source && !controller.signal.aborted && !revoked;
      let opened = false;
      source.onopen = () => {
        if (!current()) return;
        opened = true;
        if (reconnecting) {
          // Allow the stream's initial check to satisfy the revalidation.
          // Old servers have no consent events, so refresh those too.
          consentRetry = window.setTimeout(() => {
            if (current() && opened) consentStream.reconnected();
          }, 250);
          reconnecting = false;
        }
        setConnection('connected');
        refresh();
      };
      source.addEventListener('ready', () => { if (current()) refresh(); });
      source.addEventListener('change', event => { if (current()) changed(event); });
      source.addEventListener('access-ended', () => { if (current()) denied(); });
      source.addEventListener('consent', event => {
        if (current() && opened && navigator.onLine && source.readyState === EventSource.OPEN)
          consentStream.receive(event.data);
      });
      source.onerror = async () => {
        if (!current()) return;
        reconnecting = true;
        opened = false;
        window.clearTimeout(consentRetry);
        consentStream.lost();
        setConnection('retrying');
        try {
          await getStage(teamId, meetingId, controller.signal);
        } catch (error) {
          if (!current() || opened) return;
          if (error instanceof TeamApiError && [401, 403, 404].includes(error.status)) { denied(); return; }
        }
        if (stream === source && source.readyState === EventSource.CLOSED) {
          disconnect();
          retryTimer = window.setTimeout(connect, 3000);
        }
      };
    }
    window.addEventListener('offline', offline);
    window.addEventListener('online', connect);
    if (navigator.onLine) connect();
    else offline();
    return () => {
      controller.abort();
      disconnect();
      window.removeEventListener('offline', offline);
      window.removeEventListener('online', connect);
      if (refreshTimer !== undefined) window.clearTimeout(refreshTimer);
    };
  }, [teamId, meetingId, access.accountId, access.membershipId, checkSession, consentStream]);

  const available = verified && connection !== 'denied' && !query.checking;
  const error = query.result.kind === 'error' ? query.result.error
    : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const state = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  const loaded = !!state;
  const joinUrl = new URL(meetingPath(teamId, meetingId) + '#live-stage', window.location.origin).href;
  const fragment = window.location.hash;
  useEffect(() => {
    const section = ['#meeting-presentation', '#meeting-shared-screen', '#meeting-feedback'].includes(fragment)
      || fragment.startsWith('#agenda-');
    if (verified && (fragment === '#live-stage' || (loaded && section))) {
      document.getElementById(fragment.slice(1))?.focus();
    }
  }, [fragment, loaded, verified]);
  const close = () => setChatOpen(false);

  return <section data-view-anchor="실시간" className="team-card catalog-panel live-meeting" aria-label="발표와 회차 대화">
    <h2 id="live-stage" tabIndex={-1}>발표와 회차 대화</h2>
    <p className="team-meta" role="status">{connection === 'connected' ? '실시간 연결됨'
      : connection === 'denied' ? '회차 접근 권한을 확인해 주세요.'
      : connection === 'retrying' ? '연결이 끊겼어요. 다시 연결하는 중이에요.' : '실시간 연결을 확인하는 중이에요.'}</p>
    {connection !== 'denied' && <>
      <div className="view-panel" data-mobile-hidden={mobileView !== '실시간' || undefined}>
        {(meeting.status === 'UNSCHEDULED' || meeting.status === 'SCHEDULED') && <Suspense fallback={<p>회차 통화를 불러오는 중…</p>}>
          <MeetingCallPanel key={[teamId, meetingId, access.accountId].join('/')} {...access} verified={available && !!state}
            openChat={() => setChatOpen(true)} />
        </Suspense>}
        <MobileHelp meeting />
        {state && (meeting.status === 'UNSCHEDULED' || meeting.status === 'SCHEDULED') && <details className="meeting-summary-block">
          <summary>현장 참여 QR</summary>
          <p className="team-meta">휴대폰으로 스캔하고 팀 계정으로 로그인하면 이 회차의 발표와 대화를 열 수 있어요.</p>
          <InviteCode value={joinUrl} size={224} level="M" marginSize={4} role="img" title="회차 참여 QR 코드" style={{ maxWidth: '100%', height: 'auto' }} />
          <p><a className="team-text-link" href={joinUrl}>같은 회차 링크 열기</a></p>
        </details>}
      </div>
      {error != null && <>
        <RequestError error={error} />
        <button className="team-secondary" type="button" onClick={query.reload}>발표 다시 불러오기</button>
      </>}
      {state && <div>
        <div className="view-panel" data-mobile-hidden={mobileView !== '실시간' || undefined}>
          <StagePanel {...access} verified={available} stage={state.stage} canControl={meeting.status === 'UNSCHEDULED' || meeting.status === 'SCHEDULED'}
            revision={revision} onSaved={stage => query.update(previous => ({ ...previous, stage }))} reload={query.reload} />
        </div>
      </div>}
      {chatOpen && createPortal(<ChatDock label="통화 채팅" close={close}>
        <ChatPanel key={meetingId + access.accountId} {...access} title={meeting.title}
          openFiles={openFiles} close={close} revision={revision + chatRevision} connected={connection === 'connected'}
          canWrite={meeting.status !== 'CANCELED'}/>
      </ChatDock>, document.querySelector('.team-main')!)}
      <div className="view-panel" data-view-anchor="피드백" data-mobile-hidden={mobileView !== '피드백' || undefined}>
        {state && <MeetingFeedbackPanel {...access} verified={available} canWrite={meeting.status !== 'CANCELED'}
          stage={state.stage} materials={materials} revision={revision} />}
        {!!state?.agenda.length && <section className="meeting-summary-block" aria-label="이어받은 안건">
          <h3>이어받은 안건</h3>
          <ul className="meeting-preparations">{state.agenda.map(item => <li key={item.id}>
            <p className="meeting-summary" id={'agenda-' + item.id} tabIndex={-1}>{item.body}</p>
            <a className="team-text-link" href={meetingPath(teamId, item.sourceMeetingId) + '#meeting-feedback'}>원본 회차의 피드백</a>
          </li>)}</ul>
        </section>}
      </div>
    </>}
  </section>;
}

function StagePanel({ stage, canControl, onSaved, reload, revision, ...access }: LiveAccess & {
  stage: Stage; canControl: boolean; revision: number; onSaved: (stage: Stage) => void; reload: () => void;
}) {
  const { teamId, meetingId, accountId, leader, verified, checkSession } = access;
  const action = useTeamAction(checkSession);
  const modeId = useId();
  function change(status: Stage['status'], mode: StageMode, slideIndex: number | null, deck?: Deck) {
    void action.run(async signal => {
      try {
        const saved = await setStage(teamId, meetingId, accountId, {
          status, mode, slideIndex, materialId: deck?.id ?? stage.materialId,
          materialVersion: deck?.version ?? stage.materialVersion, expectedVersion: stage.version,
        }, signal);
        if (!signal.aborted) onSaved(saved);
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError && error.status === 409) reload();
        throw error;
      }
    });
  }
  const enabled = verified && !action.busy;
  return <section className="live-stage-card" aria-label="현재 발표">
    <div className="meeting-section-heading">
      <h3 id="meeting-presentation" tabIndex={-1}>현재 발표</h3>
      <span className="team-meta">{stage.status === 'LIVE' ? modes[stage.mode] + ' 모드'
        : stage.status === 'ENDED' ? '발표 종료' : '시작 전'}</span>
    </div>
    {stage.slide && stage.status === 'LIVE' ? <>
      <p className="team-meta">{stage.title} · v{stage.materialVersion} · {stage.slideIndex}/{stage.slideCount}장</p>
      <div className="live-slide">
        <h4>{stage.slide.title}</h4>
        <p className="meeting-summary">{stage.slide.body}</p>
      </div>
      {stage.mode === 'DISCUSSION' && stage.slide.speakerNotes && <details open className="meeting-help">
        <summary>발표 노트</summary>
        <p className="meeting-summary">{stage.slide.speakerNotes}</p>
      </details>}
    </> : <p>{stage.status === 'ENDED' ? '이 회차의 발표가 끝났어요.' : '진행 중인 발표가 없어요.'}</p>}
    {leader && canControl && (stage.status === 'LIVE' && stage.slideIndex !== null ? <div className="meeting-fields">
      <div className="meeting-field">
        <label htmlFor={modeId}>발표 화면 모드</label>
        <select id={modeId} value={stage.mode} disabled={!enabled} onChange={event =>
          change('LIVE', event.target.value as StageMode, stage.slideIndex)}>
          {Object.entries(modes).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select>
      </div>
      <div className="team-actions">
        <button type="button" className="team-secondary" disabled={!enabled || stage.slideIndex <= 1}
          onClick={() => change('LIVE', stage.mode, stage.slideIndex! - 1)}>이전 슬라이드</button>
        <button type="button" className="team-primary" disabled={!enabled || stage.slideIndex >= stage.slideCount}
          onClick={() => change('LIVE', stage.mode, stage.slideIndex! + 1)}>다음 슬라이드</button>
        <button type="button" className="team-text-button" disabled={!enabled}
          onClick={() => change('ENDED', stage.mode, stage.slideIndex)}>발표 종료</button>
      </div>
    </div> : <DeckPicker teamId={teamId} meetingId={meetingId} enabled={enabled} checkSession={checkSession} revision={revision}
      start={deck => change('LIVE', 'SLIDES', 1, deck)} />)}
    <RequestError error={action.error} />
  </section>;
}

function DeckPicker({ teamId, meetingId, enabled, checkSession, start, revision }: {
  teamId: string; meetingId: string; enabled: boolean; revision: number; checkSession: () => void; start: (deck: Deck) => void;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) => getDecks(teamId, meetingId, cursor, signal),
    [teamId, meetingId]);
  const catalog = useCatalog(read, true, checkSession, revision);
  const [selected, setSelected] = useState('');
  const id = useId();
  const deck = catalog.data?.items.find(item => item.id === selected);
  return <div className="meeting-fields">
    <CatalogStatus catalog={catalog} empty="회의 준비 문서에서 팀에 공유한 발표 초안을 선택할 수 있어요." />
    {!!catalog.data?.items.length && <div className="meeting-field">
      <label htmlFor={id}>발표할 팀 공유본</label>
      <select id={id} disabled={!enabled} value={selected} onChange={event => setSelected(event.target.value)}>
        <option value="">발표자료 선택</option>
        {catalog.data.items.map(item => <option key={item.id} value={item.id}>{item.title} · v{item.version}</option>)}
      </select>
      <div className="team-actions">
        <button type="button" className="team-primary" disabled={!enabled || !deck} onClick={() => { if (deck) start(deck); }}>발표 시작</button>
      </div>
    </div>}
    <CatalogMore catalog={catalog} />
  </div>;
}

function ChatPanel({ openFiles, close, title, membershipId, teamId, meetingId, accountId, members, verified,
  checkSession, leader, canWrite, revision, connected }: LiveAccess & {
  title: string; openFiles: () => void; close: () => void; canWrite: boolean; revision: number; connected: boolean;
}) {
  const [selectedHere, setSelectedHere] = useState('');
  const roster = useRef(members);
  useEffect(() => { roster.current = members; }, [members]);
  const history = useMemo(() => roomHistory<Chat>(async (query, signal) => {
    const page = await withTimeout(signal, 20_000, child =>
      readTeamJson<CatalogPage<Chat> & { viewer?: string }>(chatPath(teamId, meetingId) + query, child));
    // A previous deployment cannot attest the viewer. Offer a retry without
    // merging unverified history or repeatedly rechecking a valid session.
    if (!page.viewer) throw new TeamApiError(503, 'CHAT_HISTORY_UNAVAILABLE');
    if (page.viewer !== accountId) throw new TeamApiError(401, 'AUTH_REQUIRED');
    return page;
  }, undefined, 20), [teamId, meetingId, membershipId, accountId]);
  const read = useCallback(async (cursor: string | null, signal: AbortSignal) => {
    const page = await history.read(cursor, signal);
    return { ...page, items: page.items.map(message => ({ ...message,
      mine: membershipId === message.authorMembershipId,
      name: roster.current.find(member => member.membershipId === message.authorMembershipId)?.displayName ?? '이전 멤버',
    })) };
  }, [history, membershipId]);
  const sourceRead = useCallback((signal: AbortSignal) => getChatSource(teamId, meetingId, signal), [teamId, meetingId]);
  const source = useTeamQuery(sourceRead, leader, checkSession, true);
  const action = useTeamAction(checkSession);
  const chosen = source.result.kind === 'ready' ? source.result.data.message : null;
  const error = action.error ?? (leader && source.result.kind === 'error' ? source.result.error : null);
  return <ChatThread space="통화 채팅" title={title} close={close} read={read}
    audience={connected ? '이 회차의 팀원에게 공개' : '다시 연결 중 · 회차 팀원 공개'}
    tools={<button type="button" className="chat-link" onClick={openFiles}>회차 파일 주고받기</button>}
    revision={connected ? revision : undefined} paused={!verified} readOnly={!canWrite} checkSession={checkSession}
    path={chatPath(teamId, meetingId)} accountId={accountId}
    noticeAction={leader && canWrite ? {
      disabled: !verified || action.busy,
      select(id) {
        if (chosen?.id === id) { setSelectedHere(id); return; }
        void action.run(async signal => {
          const selected = await setChatSource(teamId, meetingId, accountId, id, signal);
          if (!signal.aborted) { setSelectedHere(id); source.update(() => selected); }
        });
      },
    } : undefined}
    notice={leader && (error != null || chosen) ? <>
      <RequestError error={error} />
      {chosen && canWrite && <NoticeComposer key={chosen.id} teamId={teamId} meetingId={meetingId} accountId={accountId} members={members}
          verified={verified} checkSession={checkSession} source={chosen}
          chatEditor={{ open: chosen.id === selectedHere, setOpen: open => setSelectedHere(open ? chosen.id : '') }} />}
    </> : undefined} />;
}
