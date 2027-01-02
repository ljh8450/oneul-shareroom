// Keep these shared styles in their original cascade order, in the single
// workspace stylesheet already required by every authenticated screen.
import './features/ai/fieldAssistant.css';
import './features/rich.css';
import './features/team/friend-invites.css';
import './features/today/today.css';
import { measureVisits } from './visitTiming';
import { Recent, RecentSummary, useRecentTabs } from './recentSummary';
import { dashboard as scheduleModule, screen, today } from './screens';
import { FieldAssistant } from './features/ai/FieldAssistant';
import { MobileHelp } from './features/push/MobileHelp';
import { BrandLogo } from './BrandLogo';
import { MobileIcon } from './MobileIcon';
import { FriendsLoading, FriendsPage } from './features/chat/FriendsPage';
import type { useRecentFriends } from './features/chat/useRecentFriends';
import type { Team } from './features/team/teamApi';
import { PageOpening } from './Opening';
import type { FriendList } from './features/chat/friendEntry';
import type { TakeToday } from './features/today/entry';
import { friendsPath, plannerPath } from './teamEntry';
import { lazy, Suspense, useContext, useEffect, useRef, useState, type MouseEvent } from 'react';
import type { Account } from './shared/api/session';
import { DeviceState, useDevicePush } from './features/push/devicePush';
import { TeamHome, TeamUnavailable } from './features/team/TeamHome';
import { TeamList } from './features/team/TeamList';
import { MeetingPage } from './features/meeting/MeetingPage';
import { PlannerSession, ReminderDestination } from './features/today/ConnectedPlanner';

import './features/push/notifications.css'; // MeetingReminder uses these styles too.
import { NoticeInbox } from './features/notice/NoticeInbox';
import { InboxBadge } from './features/notice/InboxBadge';
import { FirstGuide } from './features/account/FirstGuide';
import { acceptInvite } from './features/team/teamApi';
import { TeamApiError, teamErrorMessage } from './shared/api/http';
import { readTeamEntry, clearInvite, clearTeamReturn, navigateTo, inboxPath, notificationsPath, operationsPath, personalReminderPath, profilePath, teamPath, workspaceLink } from './teamEntry';
import { useTeamAction, WorkspaceRefresh } from './shared/api/useTeamRequests';
import './features/team/teams.css';
import './features/meeting/meetings.css';
import './features/notice/notices.css';
import './features/support/support.css';
import './mobile.css';
import './features/chat/chat.css';
import './features/team/workspace.css';

// Direct links can start loading code during authentication. A Today visit
// should not compete with settings or the support ticket workflow.
const profile = screen(() => import('./features/account/ProfileSettings').then(m => m.ProfileSettings));
const notifications = screen(() => import('./features/push/NotificationSettings').then(m => m.NotificationSettings));
const support = screen(() => import('./features/support/SupportPage').then(m => m.SupportPage));
const initialKind = readTeamEntry().kind;
if (initialKind === 'profile') void profile.warm();
if (initialKind === 'notifications') void notifications.warm();
if (initialKind === 'support') void support.warm();

// A tab may still reference an old hash after deployment. Keep navigation available
// and never reload automatically while the user may have an unsaved draft.
function PageUnavailable() {
  return <section className="team-card">
    <p role="alert">화면을 불러오지 못했어요. 연결을 확인하고 작성 중인 내용을 보관한 뒤 새로고침해 주세요.</p>
    <button className="team-secondary" type="button" onClick={() => location.reload()}>새로고침</button>
  </section>;
}

const unavailable = () => ({ default: PageUnavailable });
const StudyPage = lazy(() => import('./features/study/StudyPage').catch(unavailable));
const OperationsPage = lazy(() => import('./features/operations/OperationsPage').then(m => ({ default: m.OperationsPage })).catch(unavailable));

const seoulDate = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul', year: 'numeric', month: 'long', day: 'numeric', weekday: 'long',
});

function Invite({ token, account, checkSession }: {
  token: string | null;
  account: Account;
  checkSession: () => void;
}) {
  const action = useTeamAction(checkSession);
  const terminal = action.error instanceof TeamApiError && [400, 404, 409, 410].includes(action.error.status);

  function accept() {
    if (!token) return;
    void action.run(async signal => {
      try {
        const team = await acceptInvite(account.id, token, signal);
        if (signal.aborted) return;
        clearInvite();
        clearTeamReturn();
        navigateTo(teamPath(team.id), { replace: true, guide: 'member' });
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError && [400, 404, 409, 410].includes(error.status)) clearInvite();
        throw error;
      }
    });
  }

  return (
    <section className="team-card team-invite-page">
      <h1>팀 초대</h1>
      <p><strong>{account.displayName}</strong> 계정으로 참여합니다.</p>
      {action.error != null && (
        <p className="team-message team-error" role="alert">
          {action.error instanceof TeamApiError && action.error.status === 404
            ? '초대 링크를 확인할 수 없어요. 팀장에게 새 초대를 요청해 주세요.'
            : teamErrorMessage(action.error)}
        </p>
      )}
      {!token && action.error == null && (
        <p className="team-message team-error" role="alert">초대 코드가 없거나 링크가 잘렸어요. 팀장이 보낸 링크 전체를 복사해 브라우저 주소창에서 다시 열어 주세요.</p>
      )}
      <div className="team-actions">
        {token && !terminal && (
          <button className="team-primary" type="button" disabled={action.busy} onClick={accept}>
            {action.busy ? '참여 중' : '초대 수락'}
          </button>
        )}
        <a className="team-secondary" href="/teams" onClick={clearInvite}>팀 목록으로</a>
      </div>
    </section>
  );
}

export function TeamWorkspace({ account, active, entry, logoutFailed, checkSession, signOut, accountDeleted,
  friends, loadingFriends, takeFriends, prepareFriends, takeToday, takeTeams }: {
  takeTeams: (id: string) => {items: Team[]} | undefined;
  account: Account;
  friends: ReturnType<typeof useRecentFriends>;
  loadingFriends: boolean;
  takeFriends: (id: string) => FriendList | undefined;
  takeToday: TakeToday;
  prepareFriends: (link: HTMLAnchorElement) => void;
  active: boolean;
  entry: ReturnType<typeof readTeamEntry>;
  logoutFailed: boolean;
  checkSession: () => void;
  signOut: () => void;
  accountDeleted: () => void;
}) {
  useEffect(() => measureVisits(account.id), [account.id]);
  const device = useDevicePush(account.id, active, checkSession);
  const { navigating } = useContext(WorkspaceRefresh);
  const recent = useRecentTabs(active || navigating);
  // The workspace is keyed by account. Keep this one return link out of URLs and browser storage.
  const [reminderReturn, setReminderReturn] = useState<string>();
  // Survives a trip to a team, but never a new account or a reload.
  const directory = useRef({ search: '', page: 0 });
  useEffect(() => {
    if (entry.kind !== 'notifications') setReminderReturn(undefined);
  }, [entry.kind]);

  function followWorkspaceLink(event: MouseEvent<HTMLDivElement>) {
    if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    const link = event.target instanceof Element ? event.target.closest('a[href]') : null;
    if (!(link instanceof HTMLAnchorElement) || (link.target && link.target !== '_self') || link.hasAttribute('download')) return;
    if (link.getAttribute('href')?.startsWith('#')) return;
    const url = new URL(link.href);
    if (!workspaceLink(url)) return;
    event.preventDefault();
    // Tapping the active directory again returns to its controls without resetting a search or a draft.
    if (link.closest('.workspace-nav') && url.href === location.href &&
        (entry.kind === 'list' || entry.kind === 'friends' || entry.kind === 'inbox' || entry.kind === 'planner' || entry.kind === 'today')) {
      window.scrollTo({ top: 0 });
      return;
    }
    if (url.pathname === notificationsPath && entry.kind !== 'notifications') {
      setReminderReturn(personalReminderPath(link.dataset.reminderId));
    }
    navigateTo(url.pathname + url.hash);
  }

  return (
    <div className="team-site" onClick={followWorkspaceLink}>
      <a className="workspace-skip" href="#workspace-main" onClick={event => {
        event.preventDefault();
        document.getElementById('workspace-main')?.focus({ preventScroll: true });
        window.scrollTo({ top: 0 });
      }}>본문으로 건너뛰기</a>
      {active && <FieldAssistant key={location.pathname} accountId={account.id} />}
      <header className="team-header" inert={!active}>
        <div className="team-header-inner">
          <a className="team-brand" href="/" onClick={() => {
            clearInvite();
            clearTeamReturn();
          }}>
            <BrandLogo />
          </a>
          <div className="team-account" inert={!active} aria-hidden={!active}>
            <div>
              <h2>{account.displayName}님, 안녕하세요.</h2>
              {entry.kind === 'today' && <MobileHelp installOnly />}
              {entry.kind !== 'today' &&
                <time dateTime={account.today} title="오늘 · 서울 기준">{seoulDate.format(new Date(account.today))}</time>}
            </div>
            <div className="team-account-actions">
              <a className="team-text-link" href={profilePath}
                aria-current={entry.kind === 'profile' ? 'page' : undefined}>프로필 설정</a>
              <button className="team-secondary" type="button" onClick={signOut}>로그아웃</button>
            </div>
          </div>
        </div>
      </header>
      <div className="workspace-layout">
        <nav className="workspace-nav" aria-label="주요 탐색">
          <a href="/today" aria-current={entry.kind === 'today' ? 'page' : entry.kind === 'personal-reminder' ? 'location' : undefined}><MobileIcon name="today" />오늘</a>
          <a onPointerDown={() => void scheduleModule.warm()} onFocus={()=>void scheduleModule.warm()} href={plannerPath} aria-current={entry.kind === 'planner' ? 'page' : undefined}><MobileIcon name="checkList" />일정</a>
          <a href="/teams" aria-current={entry.kind === 'list' ? 'page'
            : ['today', 'planner', 'personal-reminder', 'inbox', 'notifications', 'profile', 'friends', 'study', 'support', 'operations'].includes(entry.kind) ? undefined : 'location'}><MobileIcon name="team" />팀</a>
          <a href={friendsPath} aria-label="친구 채팅" aria-current={entry.kind === 'friends' ? 'page' : entry.kind === 'study' ? 'location' : undefined}
            onPointerDown={e => {
              if (active && entry.kind !== 'friends' && (friends.recent?.expires ?? 0) <= Date.now()
                && e.isPrimary && e.button === 0 && !e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey) prepareFriends(e.currentTarget);
            }}>
            <MobileIcon name="chat" /><span>친구</span>
          </a>
          <a href={inboxPath} aria-label="알림함" aria-describedby="inbox-unread"
            aria-current={entry.kind === 'inbox' ? 'page' : undefined}><MobileIcon name="bell" />알림함
            <InboxBadge accountId={account.id} active={active} opened={entry.kind === 'inbox'} checkSession={checkSession} />
          </a>
          <a href={notificationsPath} aria-label="알림 설정" aria-current={entry.kind === 'notifications' ? 'page' : undefined}><MobileIcon name="settings" /><span><span className="settings-prefix">알림 </span>설정</span></a>
          {(account.operator || account.aiUsage || account.incidentOperator) && <a href={operationsPath} aria-current={entry.kind === 'operations' ? 'page' : undefined}><MobileIcon name="operations" />운영</a>}
        </nav>
        <main className="team-main" id="workspace-main" tabIndex={-1}>
          <Recent.Provider value={recent}>
          {navigating && !location.hash && (entry.kind === 'list' || entry.kind === 'friends' || entry.kind === 'inbox') &&
            <RecentSummary key={entry.kind} tab={entry.kind} />}
          {!active && (navigating && entry.kind === 'friends' ? <FriendsLoading /> : <PageOpening kind={entry.kind} />)}
          <DeviceState.Provider value={device.state}>
          <PlannerSession.Provider value={{ accountId: account.id, checkSession }}><div hidden={!active}>
            <FirstGuide account={account} active={active} kind={entry.kind} />
            {device.offer && entry.kind !== 'notifications' && <section className="team-card" aria-label="기기 알림">
              <p>이 기기에서 {account.displayName}님의 일정과 모임, 친구 요청, 응원·채팅 알림을 받을까요?</p>
              <div className="team-actions">
                <button className="team-primary" disabled={device.busy} onClick={device.enable}>알림 받기</button>
                <button className="team-secondary" disabled={device.busy} onClick={device.dismiss}>나중에</button>
              </div>
              {device.error != null && <p role="alert">기기 등록을 완료하지 못했어요. 알림 설정에서 다시 시도해 주세요.</p>}
            </section>}
            {active && entry.kind === 'personal-reminder' && <ReminderDestination key={entry.id} id={entry.id}/>}
            {logoutFailed && <p className="team-message team-error" role="alert">로그아웃을 완료하지 못했어요. 다시 시도해 주세요.</p>}
            {entry.kind === 'invite' && <Invite key={entry.token} token={entry.token} account={account} checkSession={checkSession} />}
            {entry.kind === 'detail' && <TeamHome key={entry.id} teamId={entry.id} accountId={account.id}
              active={active} checkSession={checkSession} />}
            {entry.kind === 'meeting' && <MeetingPage key={entry.id + ':' + entry.meetingId + ':' + entry.finalize}
              teamId={entry.id} meetingId={entry.meetingId} finalize={entry.finalize} accountId={account.id}
              device={device.state} active={active} checkSession={checkSession} />}
            {entry.kind === 'notifications' && <notifications.Screen fallback={<PageOpening kind="notifications" />} device={device} active={active}
              reminderReturn={reminderReturn} checkSession={checkSession} />}
            {entry.kind === 'inbox' && <NoticeInbox accountId={account.id} active={active} checkSession={checkSession} />}
            {entry.kind === 'friends' && (active || (navigating && !loadingFriends)) &&
              <FriendsPage accountId={account.id} verified={active} checkSession={checkSession}
                friends={friends} takeFriends={takeFriends} />}
            {active && entry.kind === 'study' && <Suspense fallback={<p role="status">공부 기록을 불러오고 있어요.</p>}>
              <StudyPage accountId={account.id} checkSession={checkSession} />
            </Suspense>}
            {entry.kind === 'support' && <support.Screen fallback={<PageOpening kind="support" />}
              accountId={account.id} active={active} checkSession={checkSession} />}
            {entry.kind === 'operations' && <Suspense fallback={<p role="status">운영 화면을 준비하고 있어요.</p>}><OperationsPage
              key={JSON.stringify([account.id, account.operator, account.aiUsage, account.incidentOperator, account.master])}
              accountId={account.id} active={active}
              checkSession={checkSession} permitted={account.operator === true} incidentAccess={!!account.incidentOperator} master={!!account.master} aiUsage={!!account.aiUsage} /></Suspense>}
            {entry.kind === 'profile' && <profile.Screen fallback={<PageOpening kind="profile" />} account={account} active={active} checkSession={checkSession}
              accountDeleted={accountDeleted} />}
            {entry.kind === 'list' && <TeamList accountId={account.id} active={active} checkSession={checkSession}
              memory={directory.current} takeTeams={takeTeams} />}
            {(entry.kind === 'today' || entry.kind === 'planner') && <today.Screen planner={entry.kind === 'planner'} fallback={<PageOpening kind={entry.kind} />} accountId={account.id} accountToday={account.today} active={active} checkSession={checkSession}
              taskId={entry.taskId} date={entry.date} takeToday={takeToday} />}
            {entry.kind === 'not-found' && <TeamUnavailable />}
          </div></PlannerSession.Provider>
          </DeviceState.Provider>
          </Recent.Provider>
        </main>
      </div>
    </div>
  );
}
