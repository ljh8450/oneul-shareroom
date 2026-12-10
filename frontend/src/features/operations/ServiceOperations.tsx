import { useCallback, useState } from 'react';
import { RequestError } from '../../shared/ui/RequestError';
import { readTeamJson, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

type Access = { accountId: string; active: boolean; checkSession: () => void };
type RoleState = { displayName: string; aiUsage: boolean; teams: {id: string; name: string}[] };
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function ServiceRoles({ active, accountId, checkSession }: Access) {
  const [target, setTarget] = useState('');
  const [selected, setSelected] = useState('');
  return <section className="team-card catalog-panel"><h2>계정 역할 관리</h2>
    <form className="meeting-fields" onSubmit={e => {e.preventDefault(); setSelected(target.trim());}}>
      <label>대상 계정 ID <input value={target} onChange={e => {setTarget(e.target.value); setSelected('');}} /></label>
      <p>사용자가 프로필에서 확인한 계정 ID로 조회합니다.</p>
      <button className="team-secondary" disabled={!active || !uuid.test(target.trim())}>계정 확인</button>
    </form>
    {selected && <RoleEditor key={selected} {...{target: selected, accountId, active, checkSession}} />}
  </section>;
}

function RoleEditor({target, accountId, active, checkSession}: Access & {target: string}) {
  const url = '/api/operator/roles/' + encodeURIComponent(target);
  const read = useCallback((signal: AbortSignal) => readTeamJson<RoleState>(url, signal), [url]);
  const query = useTeamQuery(read, active, checkSession);
  const action = useTeamAction(checkSession);
  const [team, setTeam] = useState('');
  const [notice, setNotice] = useState('');
  function save(role: string, teamId: string | null, enabled: boolean) {
    setNotice('');
    void action.run(async signal => {
      const response = await write(url, accountId, signal, {method: 'PUT', body: JSON.stringify({role, teamId, enabled})});
      const state: RoleState = await response.json();
      if (!signal.aborted) {query.update(() => state); setNotice(enabled ? '역할을 부여했어요.' : '역할을 회수했어요.');}
    });
  }
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  return <><RequestError error={action.error || (query.result.kind === 'error' ? query.result.error : null)} />
    {data && <fieldset disabled={!active || query.checking || action.busy} className="meeting-fields">
      <legend>{data.displayName} · 역할</legend>
      <button type="button" className="team-secondary" onClick={() => save('AI_USAGE', null, !data.aiUsage)}>
        AI 통계 열람 {data.aiUsage ? '회수' : '부여'}</button>
      <label>담당 팀 ID <input value={team} onChange={e => setTeam(e.target.value.trim())} /></label>
      <button type="button" className="team-secondary" disabled={!uuid.test(team) || data.teams.some(t => t.id === team)}
        onClick={() => save('TEAM_OPERATOR', team, true)}>이 팀의 운영 역할 부여</button>
      {data.teams.map(t => <button type="button" className="team-text-button" key={t.id}
        onClick={() => save('TEAM_OPERATOR', t.id, false)}>{t.name} 운영 역할 회수</button>)}
    </fieldset>}
    {notice && <p role="status">{notice}</p>}</>;
}
