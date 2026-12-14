import { MobileIcon } from '../../MobileIcon';
import { useMobileViews } from '../../shared/ui/useMobileViews';
import { MobileHelp } from '../push/MobileHelp';
import { useState } from 'react';
import type { Account } from '../../shared/api/session';
import { teamErrorMessage, write } from '../../shared/api/http';
import { supportPath } from '../../teamEntry';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { RoleHelp } from './RoleHelp';
import { GuideButton } from './FirstGuide';
import { DataSettings } from './DataSettings';

export function ProfileSettings({ account, active, checkSession, accountDeleted }: {
  account: Account; active: boolean; checkSession: () => void; accountDeleted: () => void;
}) {
  const action = useTeamAction(checkSession);
  const [draft, setDraft] = useState<string | null>(null);
  const [copied, setCopied] = useState('');
  const [saved, setSaved] = useState(false);
  const displayName = (draft ?? account.displayName).trim();

  const views = useMobileViews('프로필');
  return <>
    {views.navigation('계정 보기', ['프로필', '도움말', '내 데이터'])}
    <div className="view-panel" {...views.panel('프로필')}>
      <section className="team-card team-settings" aria-labelledby="profile-heading">
      <h1 id="profile-heading">프로필 설정</h1>
      <form onSubmit={event => {
        event.preventDefault();
        void action.run(async signal => {
          await write('/api/me', account.id, signal, { method: 'PATCH', body: JSON.stringify({ displayName }) });
          if (signal.aborted) return;
          setDraft(null);
          setSaved(true);
          checkSession();
        });
      }}>
        <label htmlFor="profile-display-name">표시 이름</label>
        <input id="profile-display-name" required value={draft ?? account.displayName}
          disabled={action.busy} onChange={event => {
            setDraft(event.target.value);
            setSaved(false);
            action.setError(null);
          }} aria-describedby="profile-display-name-help" />
        <p id="profile-display-name-help" className="team-meta">팀과 자료에 표시할 이름을 80자 이내로 입력하세요.</p>
        <div className="team-actions">
          <button className="team-primary" type="submit"
            disabled={action.busy || !displayName || [...displayName].length > 80 || displayName === account.displayName}>
            {action.busy ? '저장 중' : '표시 이름 저장'}
          </button>
        </div>
      </form>
      {saved && <p className="team-message" role="status">표시 이름을 저장했어요.</p>}
      {action.error != null && <p className="team-message team-error" role="alert">{teamErrorMessage(action.error)}</p>}
      <a className="support-entry profile-support" href={supportPath} aria-label="고객센터">
        <MobileIcon name="support" />
        <span>고객센터<small>문의하기 · 답변 확인</small></span>
        <span aria-hidden="true">›</span>
      </a>
    </section>
      <button type="button" className="team-text-button" onClick={async () => {
        try { await navigator.clipboard.writeText(account.id); setCopied('고객센터 문의용 계정 번호를 복사했어요.'); }
        catch { setCopied('브라우저의 복사 권한을 확인하세요.'); }
      }}>고객센터용 계정 번호 복사</button>
      {copied && <p role="status">{copied}</p>}
    </div>
    <div className="view-panel" {...views.panel('도움말')}>
      <section className="team-card team-settings">
        <h2>기능별 이용 안내</h2>
        <p>개인 일정부터 팀 업무, 통화, 알림까지 원하는 기능을 검색해 보세요.</p>
        {active && <GuideButton account={account} />}
      </section>
      <MobileHelp key={account.id} />
      <RoleHelp />
    </div>
    <div className="view-panel" {...views.panel('내 데이터')}>
      <DataSettings accountId={account.id} active={active} checkSession={checkSession} accountDeleted={accountDeleted} />
    </div>
  </>;
}
