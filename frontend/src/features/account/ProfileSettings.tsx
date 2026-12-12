import { MobileHelp } from '../push/MobileHelp';
import { useState } from 'react';
import type { Account } from '../../shared/api/session';
import { teamErrorMessage, write } from '../../shared/api/http';
import { supportPath } from '../../teamEntry';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { RoleHelp } from './RoleHelp';
import { DataSettings } from './DataSettings';

export function ProfileSettings({ account, active, checkSession, accountDeleted }: {
  account: Account; active: boolean; checkSession: () => void; accountDeleted: () => void;
}) {
  const action = useTeamAction(checkSession);
  const [draft, setDraft] = useState<string | null>(null);
  const [saved, setSaved] = useState(false);
  const displayName = (draft ?? account.displayName).trim();

  return <><section className="team-card team-settings" aria-labelledby="profile-heading">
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
    <a className="team-text-link" href={supportPath}>내 문의</a>
  </section>
    <p>내 계정 ID · <code>{account.id}</code></p>
    <MobileHelp key={account.id} accountId={account.id} />
    <RoleHelp />
    <DataSettings accountId={account.id} active={active} checkSession={checkSession} accountDeleted={accountDeleted} />
  </>;
}
