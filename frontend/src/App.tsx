import { useCallback, useEffect, useState } from 'react';
import googleLogo from './assets/google-g.png';
import { googleLoginPath } from './session';
import { captureInvite, clearInvite, clearTeamReturn, readTeamEntry, rememberTeamReturn } from './teamEntry';
import { TeamWorkspace } from './TeamWorkspace';
import { useSession } from './useSession';

const signedOutMessages = {
  'signed-out': '로그아웃했어요.',
  expired: '로그인 시간이 만료됐어요. 다시 로그인해 주세요.',
  'login-failed': 'Google 로그인을 완료하지 못했어요. 다시 시도해 주세요.',
};

export function App() {
  const { state, refresh, signOut } = useSession();
  const isBusy = state.kind === 'checking' || state.kind === 'signing-out';
  const active = state.kind === 'signed-in';
  const account = state.kind === 'signed-in' || state.kind === 'checking' ? state.account : undefined;
  const checkSession = useCallback(() => { void refresh(); }, [refresh]);
  const [entry, setEntry] = useState(readTeamEntry);

  useEffect(() => {
    function updateEntry() {
      captureInvite();
      setEntry(readTeamEntry());
    }
    window.addEventListener('hashchange', updateEntry);
    window.addEventListener('popstate', updateEntry);
    return () => {
      window.removeEventListener('hashchange', updateEntry);
      window.removeEventListener('popstate', updateEntry);
    };
  }, []);

  async function leaveAccount() {
    if (!await signOut()) return;
    clearInvite();
    clearTeamReturn();
    window.history.replaceState(window.history.state, '', '/');
    setEntry(readTeamEntry());
  }

  return (
    <>
      <div className={active ? undefined : 'site'} hidden={active}>
        <header className="site-header">
          <span className="brand-mark" aria-hidden="true" />
          <span>오늘, 공유함</span>
        </header>
        <main className="auth-layout">
          <section className="intro">
            <h1>오늘의 계획에서<br />다음 모임까지.</h1>
            <div className="paper-stack" aria-hidden="true">
              <div className="sheet sheet-back" />
              <div className="sheet sheet-middle" />
              <div className="sheet sheet-top">
                <span className="paper-dot" />
                <span className="paper-line" />
                <span className="paper-line short" />
              </div>
            </div>
          </section>
          <section className="session-panel" aria-label="계정과 로그인" aria-busy={isBusy}>
            {isBusy && (
              <div className="loading" role="status">
                <span className="spinner" aria-hidden="true" />
                <span>{state.kind === 'checking' ? '로그인 상태를 확인하고 있어요.' : '로그아웃하고 있어요.'}</span>
              </div>
            )}
            {state.kind === 'signed-out' && (
              <div className="session-content">
                <h2>{entry.kind === 'invite' ? '팀 초대' : '로그인'}</h2>
                {entry.kind === 'invite' && <p>로그인한 뒤 팀 초대를 수락하세요.</p>}
                {state.reason && (
                  <p className="notice" role={state.reason === 'signed-out' ? 'status' : 'alert'}>
                    {signedOutMessages[state.reason]}
                  </p>
                )}
                <a className="google-sign-in" href={googleLoginPath} onClick={rememberTeamReturn}>
                  <img src={googleLogo} alt="" width="18" height="18" />
                  <span>Google로 로그인</span>
                </a>
              </div>
            )}
            {state.kind === 'unavailable' && (
              <div className="session-content">
                <h2>연결을 확인해 주세요</h2>
                <p className="notice" role="alert">로그인 상태를 확인하지 못했어요.</p>
                <button className="secondary-button" type="button" onClick={() => void refresh()}>
                  다시 시도
                </button>
              </div>
            )}
          </section>
        </main>
      </div>
      {account && (
        <div hidden={!active}>
          <TeamWorkspace key={account.id} account={account} active={active} entry={entry} checkSession={checkSession}
            logoutFailed={state.kind === 'signed-in' && state.logoutFailed} signOut={() => void leaveAccount()} />
        </div>
      )}
    </>
  );
}
