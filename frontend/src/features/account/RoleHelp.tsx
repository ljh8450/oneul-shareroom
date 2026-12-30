import { useEffect, useState } from 'react';
import { supportPath, teamPath } from '../../teamEntry';

type Guide = 'leader' | 'member';

function Instructions({ role, teamId }: { role: Guide; teamId?: string }) {
  return <>
    {role === 'leader' ? <>
      <p>팀 홈에서 ‘초대 링크’를 발급해 한 명에게 보내세요. 새 링크를 만들면 이전 링크가 취소되니 참여를 확인한 뒤 다음 사람을 초대하세요.</p>
      <p>회차의 ‘회의 준비 문서’에서 ‘발표자료 인터뷰’를 열고 ‘예시 초안 만들기’를 누르세요. ‘공유 미리보기’에서 내용을 확인한 뒤 ‘이 버전 공유’를 선택하세요.</p>
      <p>‘발표와 회차 대화’에서 ‘발표할 팀 공유본’을 선택한 뒤 ‘발표 시작’을 누르세요.</p>
      {teamId && <a className="team-text-link" href={teamPath(teamId) + '#team-invites'}>팀 홈에서 초대하기</a>}
    </> : <p>팀 홈의 ‘현재 회차’에서 일정과 준비를 확인하세요. ‘회차 상세’에서 맡은 준비를 ‘내 오늘에 담기’로 추가할 수 있어요. 열린 회차가 없다면 팀장이 등록한 뒤 다시 확인하세요.</p>}
    <p><a className="team-text-link" href={supportPath}>고객센터</a>에서 새 문의를 등록하거나 ‘내 문의’에서 답변을 확인하세요.</p>
  </>;
}

export function RoleHelp() {
  return <section className="team-card team-settings">
    <h2>팀 이용 도움말</h2>
    <details><summary>멤버 · 회차 준비 확인</summary><Instructions role="member" /></details>
    <details><summary>팀장 · 초대와 발표</summary><Instructions role="leader" /></details>
  </section>;
}

export function Welcome({ role, teamId }: { role: Guide; teamId: string }) {
  const [visible, setVisible] = useState(() => window.history.state?.guide === role);
  useEffect(() => {
    if (visible && window.history.state?.guide === role) {
      window.history.replaceState(null, '');
    }
  }, [visible, role]);
  if (!visible) return null;
  return <section className="team-card team-settings role-welcome" aria-label="시작 안내">
    <h2>{role === 'leader' ? '첫 회차를 만들었어요' : '팀에 참여했어요'}</h2>
    <details>
      <summary>{role === 'leader' ? '멤버 초대와 발표 방법' : '내 준비 확인 방법'}</summary>
      <Instructions role={role} teamId={teamId} />
    </details>
    <div className="team-actions">
      <button type="button" className="team-text-button" onClick={() => setVisible(false)}>안내 건너뛰기</button>
      <small>프로필 설정에서 다시 볼 수 있어요.</small>
    </div>
  </section>;
}
