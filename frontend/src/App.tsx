import { OpeningPanels } from './features/today/openingPanels';
import { MobileHelp } from './features/push/MobileHelp';
import { AnalyticsConsent, AnalyticsSettings } from './features/account/AnalyticsConsent';
import { BrandLogo } from './BrandLogo';
import { DemoLink, Opening } from './Opening';
import { MobileIcon } from './MobileIcon';
import { useCallback, useEffect, useState } from 'react';
import googleLogo from './assets/google-g.png';
import landscape from '../public/icons/about-hills.svg?raw';
import { clearDeviceAfterLogout, receiptFor } from './features/push/devicePush';
import { googleLoginPath } from './features/account/session';
import { clearFriendInvite, captureInvite, clearInvite, clearTeamReturn, readTeamEntry, rememberTeamReturn, teamNavigation } from './teamEntry';
import { workspace, today } from './screens';
import { useRecentFriends } from './features/chat/useRecentFriends';
import { rememberLoginAttempt, useSession } from './features/account/useSession';
import { WorkspaceRefresh } from './shared/api/useTeamRequests';

const loginLandscape = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(landscape);

const signedOutMessages = {
  'signed-out': '로그아웃했어요.',
  expired: '로그인 시간이 만료됐어요. 다시 로그인해 주세요.',
  'login-failed': 'Google 로그인을 완료하지 못했어요. 다시 시도해 주세요.',
  'account-deleted': '계정을 삭제했어요. 모든 기기에서 로그아웃했어요.',
};

export function App() {
  const { state, refresh, signOut, finishSession, workspaceRevision, checkingSession, takeFriends, prepareFriends, takeToday, takeTeams, panels } = useSession();
  const isBusy = state.kind === 'checking' || state.kind === 'signing-out';
  const active = state.kind === 'signed-in';
  const account = 'account' in state ? state.account : undefined;
  const checkingWorkspace = state.kind === 'checking' && Boolean(account);
  const navigating = state.kind === 'checking' && !!state.navigating;
  const friends = useRecentFriends(active || navigating ? account?.id : undefined);
  const previewExpires = friends.recent?.expires ?? 0;
  const checkSession = useCallback(() => { void refresh(); }, [refresh]);
  const [entry, setEntry] = useState(readTeamEntry);

  useEffect(() => {
    if (account && entry.kind === 'today') void today.warm();
  }, [account, entry.kind]);

  useEffect(() => {
    let path = window.location.pathname;
    function updateEntry() {
      if (path === '/invite' && window.location.pathname !== path) clearInvite();
      if (path === '/friends' && window.location.pathname !== path) clearFriendInvite();
      captureInvite();
      setEntry(readTeamEntry());
      if (path !== window.location.pathname) {
        path = window.location.pathname;
        void refresh({ navigation: true, hasPreview: previewExpires > Date.now() && !location.hash });
      }
    }
    window.addEventListener('hashchange', updateEntry);
    window.addEventListener('popstate', updateEntry);
    window.addEventListener(teamNavigation, updateEntry);
    return () => {
      window.removeEventListener('hashchange', updateEntry);
      window.removeEventListener('popstate', updateEntry);
      window.removeEventListener(teamNavigation, updateEntry);
    };
  }, [refresh, previewExpires]);

  async function leaveAccount() {
    if (!account) return;
    const device = receiptFor(account.id);
    if (!await signOut(account.id, device?.id)) return;
    resetWorkspace();
  }

  function resetWorkspace() {
    if (account) void clearDeviceAfterLogout(account.id).catch(() => {});
    clearInvite();
    clearFriendInvite();
    clearTeamReturn();
    window.history.replaceState(window.history.state, '', '/');
    setEntry(readTeamEntry());
  }

  return (
    <>
      <AnalyticsConsent signedIn={Boolean(account)} />
      {state.kind === 'checking' && !checkingWorkspace && <Opening />}
      {state.kind === 'signing-out' && (
        <main className="session-loading" aria-label="계정 확인">
          <p className="loading" role="status">
            <span className="spinner" aria-hidden="true" />
            <span>로그아웃하고 있어요.</span>
          </p>
        </main>
      )}
      {!isBusy && !active && <div className="site">
        <header className="site-header">
          <BrandLogo />
          {entry.kind !== 'invite' && entry.kind !== 'meeting' &&
            <a href="https://oneul-shareroom-guide.dev-miniberry.workers.dev/">서비스 소개와 이용 가이드<span aria-hidden="true"> ↗</span></a>}
        </header>
        <main className="auth-layout">
          <section className="intro">
            <h1><span>오늘의 플래너</span>내 할 일과<br />팀 약속을 한눈에</h1>
            <img src={loginLandscape} alt="" width="220" height="96" />
          </section>
          <section className="session-panel" aria-label="계정과 로그인">
            {state.kind === 'signed-out' && (
              <div className="session-content">
                <h2>{entry.kind === 'invite' ? '팀 초대' : entry.kind === 'friends' ? '친구 채팅' : entry.kind === 'study' ? '같이 공부' : '로그인'}</h2>
                {entry.kind === 'invite' && <p>로그인한 뒤 팀 초대를 수락하세요.</p>}
                {entry.kind === 'friends' && <p>로그인한 뒤 친구 요청을 확인하고 대화를 시작하세요.</p>}
                {entry.kind === 'study' && <p>로그인한 뒤 친구들이 공유한 공부 기록을 확인하세요.</p>}
                {entry.kind === 'list' && <p>로그인하면 참여 중인 팀을 보거나 새 팀을 만들 수 있어요.</p>}
                {entry.kind === 'inbox' && <p>로그인하고 내게 온 알림을 확인하세요.</p>}
                {entry.kind === 'meeting' && <p>로그인한 뒤 회차를 볼 수 있어요.</p>}
                {state.reason && (
                  <p className="notice" role={state.reason === 'signed-out' || state.reason === 'account-deleted' ? 'status' : 'alert'}>
                    {signedOutMessages[state.reason]}
                  </p>
                )}
                <a className="google-sign-in" href={googleLoginPath} onClick={() => {
                  rememberTeamReturn();
                  rememberLoginAttempt();
                }}>
                  <img src={googleLogo} alt="" width="18" height="18" />
                  <span>Google로 로그인</span>
                </a>
                <DemoLink />
                {entry.kind !== 'invite' && entry.kind !== 'meeting' &&
                  <nav className="try-sections" aria-label="기능별 체험">
                    <a href="/demo.html#teams" target="_blank" rel="noopener noreferrer"><MobileIcon name="team" />팀</a>
                    <a href="/demo.html#friends" target="_blank" rel="noopener noreferrer"><MobileIcon name="chat" />친구</a>
                    <a href="/demo.html#inbox" target="_blank" rel="noopener noreferrer"><MobileIcon name="bell" />알림함</a>
                  </nav>}
                <p className="session-note">로그인은 최대 30일간 유지돼요. 공용 기기에서는 사용 후 로그아웃해 주세요.</p>
                <div className="session-options">
                  <MobileHelp installOnly />
                  <AnalyticsSettings />
                </div>
              </div>
            )}
            {state.kind === 'unavailable' && (
              <div className="session-content">
                <h2>연결을 확인해 주세요</h2>
                <p className="notice" role="alert">{state.logoutFailed
                  ? '로그아웃 완료를 확인하지 못했어요. 연결을 확인한 뒤 다시 시도해 주세요.'
                  : '로그인 상태를 확인하지 못했어요.'}</p>
                <button className="secondary-button" type="button" onClick={() => void refresh()}>
                  다시 시도
                </button>
                <DemoLink />
              </div>
            )}
          </section>
        </main>
      </div>}
      {account && (
        <div hidden={!active && !checkingWorkspace} inert={!active && !navigating}>
          <WorkspaceRefresh.Provider value={{ workspaceRevision, checkingSession, navigating }}>
            <OpeningPanels.Provider value={panels.read}>
              <workspace.Screen fallback={<Opening />} key={account.id} account={account} active={active} entry={entry} checkSession={checkSession}
                friends={friends} loadingFriends={state.kind === 'checking' && !!state.loadingFriends} takeFriends={takeFriends}
                takeToday={takeToday} takeTeams={takeTeams}
                prepareFriends={prepareFriends}
                logoutFailed={state.kind === 'signed-in' && state.logoutFailed} signOut={() => void leaveAccount()}
                accountDeleted={() => {
                  finishSession('account-deleted');
                  try { localStorage.removeItem('shareroom.today-visited.' + account.id); } catch { /* Storage can be blocked. */ }
                  resetWorkspace();
                }} />
            </OpeningPanels.Provider>
          </WorkspaceRefresh.Provider>
        </div>
      )}
    </>
  );
}
