import { BrandLogo } from './BrandLogo.tsx';
import type { readTeamEntry } from './teamEntry';
import { MobileIcon } from './MobileIcon.tsx';

const names = {
  today: '오늘', planner: '일정', list: '내 팀', friends: '친구', inbox: '알림함', detail: '팀 홈',
  notifications: '알림 설정', meeting: '회차', invite: '팀 초대', study: '같이 공부',
  profile: '프로필 설정', support: '고객센터', operations: '운영', 'personal-reminder': '개인 알림',
  'not-found': '내 팀',
};

export function DemoLink({ href = '/demo.html' }: { href?: '/demo.html' | '/demo-app.html' }) {
  return <a className="demo-entry" href={href} target="_blank" rel="noopener noreferrer">
    <MobileIcon name="phone" />로그인 없이 체험하기<span aria-hidden="true">↗</span>
  </a>;
}

export function PageOpening({ kind }: { kind: ReturnType<typeof readTeamEntry>['kind'] }) {
  return <div className="page-opening" role="status" aria-label={names[kind] + ' 불러오는 중'}>
    <div aria-hidden="true">
      <strong>{names[kind]}</strong>
      <div className="opening-rows"><i /><i /><i /></div>
    </div>
  </div>;
}

export function Opening() {
  return <main className="start-view" aria-label="계정 확인">
    <BrandLogo />
    <div className="start-track" role="status" aria-label="로그인 상태 확인 중" />
    <DemoLink />
  </main>;
}
