import { OpeningPanels } from './features/today/openingPanels';
import { MobileHelp } from './features/push/MobileHelp';
import { AnalyticsConsent, AnalyticsSettings } from './features/account/AnalyticsConsent';
import { LoginPage, SignIn } from './LoginPage';
import { DemoLink, Opening } from './Opening';
import { useCallback, useEffect, useState } from 'react';
import devLogo from './assets/google-g.png';
import landscape from '../public/icons/about-hills.svg?raw';
import { clearDeviceAfterLogout, receiptFor } from './features/push/devicePush';
import { clearFriendInvite, captureInvite, clearInvite, clearTeamReturn, readTeamEntry, rememberTeamReturn, teamNavigation } from './teamEntry';
import { workspace, today, dashboard } from './screens';
import { useRecentFriends } from './features/chat/useRecentFriends';
import { rememberLoginAttempt, useSession } from './features/account/useSession';
import { WorkspaceRefresh } from './shared/api/useTeamRequests';

// The production template is part of the document even when its guest view
// isn't shown. Reuse the same sources without shipping them again in JS.
const guestImages = document.querySelector<HTMLTemplateElement>('#guest-home')?.content;
const loginLandscape = import.meta.env.PROD
  ? guestImages?.querySelector<HTMLImageElement>('.intro img')?.src ?? '/icons/about-hills.svg'
  : 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(landscape);
const googleLogo = import.meta.env.PROD
  ? guestImages?.querySelector<HTMLImageElement>('.google-sign-in img')?.src ?? ''
  : devLogo;

const signedOutMessages = {
  'signed-out': '로그아웃했어요.',
  expired: '로그인 시간이 만료됐어요. 다시 로그인해 주세요.',
  'login-failed': 'Google 로그인을 완료하지 못했어요. 다시 시도해 주세요.',
  'account-deleted': '계정을 삭제했어요. 모든 기기에서 로그아웃했어요.',
};

export function App({ initialGuest = false }: { initialGuest?: boolean }) {
  const [interactive, setInteractive] = useState(!initialGuest);
  useEffect(() => { if (initialGuest) setInteractive(true); }, [initialGuest]);
  const { state, refresh, signOut, finishSession, workspaceRevision, checkingSession, takeFriends, prepareFriends, takeToday, takeTeams, panels } = useSession(initialGuest);
  const isBusy = state.kind === 'checking' || state.kind === 'signing-out';
  const active = state.kind === 'signed-in';
  const account = 'account' in state ? state.account : undefined;
  const checkingWorkspace = state.kind === 'checking' && Boolean(account);
  const navigating = state.kind === 'checking' && !!state.navigating;
  const friends = useRecentFriends(active || navigating ? account?.id : undefined);
  const previewExpires = friends.recent?.expires ?? 0;
  const checkSession = useCallback(() => { void refresh({ fromWorkspace: true }); }, [refresh]);
  const [entry, setEntry] = useState(readTeamEntry);

  useEffect(() => {
    if (account && (entry.kind === 'today' || entry.kind === 'planner')) void today.warm();
    if (account && entry.kind === 'planner') void dashboard.warm();
  }, [account, entry.kind]);

  useEffect(() => {
    let path = window.location.pathname;
    function updateEntry() {
      if (path === '/invite' && window.location.pathname !== path) clearInvite();
      if (path === '/friends' && window.location.pathname !== path) clearFriendInvite();
      captureInvite();
      setEntry(readTeamEntry());
      if (path !== window.location.pathname) {
        const isDayView = (value: string) => value === '/' || value === '/today' || value === '/planner';
        const switchingView = isDayView(path) && isDayView(window.location.pathname);
        path = window.location.pathname;
        // Today and Planner share one day editor and timer. Keep them mounted
        // during revalidation, just like returning to a visible tab.
        void refresh(switchingView ? { background: true, daySwitch: true }
          : { navigation: true, hasPreview: previewExpires > Date.now() && !location.hash });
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
      {interactive && <AnalyticsConsent signedIn={Boolean(account)} />}
      {state.kind === 'checking' && !checkingWorkspace && <Opening />}
      {state.kind === 'signing-out' && (
        <main className="session-loading" aria-label="계정 확인">
          <p className="loading" role="status">
            <span className="spinner" aria-hidden="true" />
            <span>로그아웃하고 있어요.</span>
          </p>
        </main>
      )}
      {!isBusy && !active && <LoginPage kind={entry.kind} landscape={loginLandscape}>
        {state.kind === 'signed-out' && <SignIn kind={entry.kind} logo={googleLogo}
          demo={interactive && import.meta.env.PROD && location.pathname === '/' ? '/demo-app.html' : '/demo.html'}
          onLogin={() => {
            rememberTeamReturn();
            rememberLoginAttempt();
          }}
          notice={state.reason && (
            <p className="notice" role={state.reason === 'signed-out' || state.reason === 'account-deleted' ? 'status' : 'alert'}>
              {signedOutMessages[state.reason]}
            </p>
          )}>
          {interactive && <><MobileHelp installOnly /><AnalyticsSettings /></>}
        </SignIn>}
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
      </LoginPage>}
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
