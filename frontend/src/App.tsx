import googleLogo from './assets/google-g.png';
import { googleLoginPath } from './session';
import { useSession } from './useSession';

const seoulDate = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul', year: 'numeric', month: 'long', day: 'numeric', weekday: 'long',
});

const signedOutMessages = {
  'signed-out': '로그아웃했어요.',
  expired: '로그인 시간이 만료됐어요. 다시 로그인해 주세요.',
  'login-failed': 'Google 로그인을 완료하지 못했어요. 다시 시도해 주세요.',
};

export function App() {
  const { state, refresh, signOut } = useSession();
  const isBusy = state.kind === 'checking' || state.kind === 'signing-out';

  return (
    <div className="site">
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
              <h2>로그인</h2>
              {state.reason && (
                <p className="notice" role={state.reason === 'signed-out' ? 'status' : 'alert'}>
                  {signedOutMessages[state.reason]}
                </p>
              )}
              <a className="google-sign-in" href={googleLoginPath}>
                <img src={googleLogo} alt="" width="18" height="18" />
                <span>Google로 로그인</span>
              </a>
            </div>
          )}
          {state.kind === 'signed-in' && (
            <div className="session-content">
              <h2><span className="account-name">{state.account.displayName}</span>님,<br />안녕하세요.</h2>
              <div className="today">
                <span className="today-label">오늘 · 서울 기준</span>
                <time dateTime={state.account.today}>
                  {seoulDate.format(new Date(state.account.today))}
                </time>
              </div>
              {state.logoutFailed && (
                <p className="notice" role="alert">로그아웃을 완료하지 못했어요. 다시 시도해 주세요.</p>
              )}
              <button className="secondary-button" type="button" onClick={() => void signOut()}>
                로그아웃
              </button>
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
  );
}
