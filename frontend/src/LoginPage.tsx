import type { ReactNode } from 'react';
import { googleLoginPath } from './features/account/session.ts';
import { BrandLogo } from './BrandLogo.tsx';
import { DemoLink } from './Opening.tsx';
import { MobileIcon } from './MobileIcon.tsx';
import type { readTeamEntry } from './teamEntry';

type Kind = ReturnType<typeof readTeamEntry>['kind'];

export function LoginPage({ kind, landscape, children }: {
  kind: Kind; landscape: string; children: ReactNode;
}) {
  return <div className="site">
    <header className="site-header">
      <BrandLogo />
      {kind !== 'invite' && kind !== 'meeting' &&
        <a href="https://oneul-shareroom-guide.dev-miniberry.workers.dev/">소개와 이용 가이드<span aria-hidden="true"> ↗</span></a>}
    </header>
    <main className="auth-layout">
      <section className="intro">
        <h1><span>오늘의 플래너</span>내 할 일과<br />팀 약속을 한눈에</h1>
        <img src={landscape} alt="" width="220" height="96" />
      </section>
      <section className="session-panel" aria-label="계정과 로그인">
        {children}
      </section>
    </main>
  </div>;
}

// Shared with the build-time guest template. Only native links are enabled
// before the application attaches the interactive settings.
export function SignIn({ kind, logo, demo = '/demo.html', onLogin, notice, children }: {
  demo?: '/demo.html' | '/demo-app.html';
  kind: Kind; logo: string; onLogin?: () => void; notice?: ReactNode; children?: ReactNode;
}) {
  return <div className="session-content">
    <h2>{kind === 'invite' ? '팀 초대' : kind === 'friends' ? '친구 채팅' : kind === 'study' ? '같이 공부' : '로그인'}</h2>
    {kind === 'invite' && <p>로그인한 뒤 팀 초대를 수락하세요.</p>}
    {kind === 'friends' && <p>로그인한 뒤 친구 요청을 확인하고 대화를 시작하세요.</p>}
    {kind === 'study' && <p>로그인한 뒤 친구들이 공유한 공부 기록을 확인하세요.</p>}
    {kind === 'list' && <p>로그인하면 참여 중인 팀을 보거나 새 팀을 만들 수 있어요.</p>}
    {kind === 'planner' && <p>로그인하면 내 주간 계획과 월간 회고를 볼 수 있어요.</p>}
    {kind === 'inbox' && <p>로그인하고 내게 온 알림을 확인하세요.</p>}
    {kind === 'meeting' && <p>로그인한 뒤 회차를 볼 수 있어요.</p>}
    {notice}
    <a className="google-sign-in" href={googleLoginPath} onClick={onLogin}>
      <img src={logo} alt="" width="18" height="18" />
      <span>Google로 로그인</span>
    </a>
    <p className="session-note">로그인은 최대 30일간 유지돼요. 공용 기기에서는 사용 후 로그아웃해 주세요.</p>
    <DemoLink href={demo} />
    {kind !== 'invite' && kind !== 'meeting' &&
      <nav className="try-sections" aria-label="기능별 체험">
        <a href={demo + '#planner'} target="_blank" rel="noopener noreferrer"><MobileIcon name="today" />일정</a>
        <a href={demo + '#teams'} target="_blank" rel="noopener noreferrer"><MobileIcon name="team" />팀</a>
        <a href={demo + '#friends'} target="_blank" rel="noopener noreferrer"><MobileIcon name="chat" />친구</a>
        <a href={demo + '#inbox'} target="_blank" rel="noopener noreferrer"><MobileIcon name="bell" />알림함</a>
      </nav>}
    <div className="session-options">
      {children}
    </div>
  </div>;
}

export function GuestHome({ logo, landscape }: { logo: string; landscape: string }) {
  return <LoginPage kind="today" landscape={landscape}>
    <SignIn kind="today" logo={logo} />
  </LoginPage>;
}
