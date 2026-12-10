import { useCallback, useState } from 'react';
import { kinds } from './AiPanel';
import { RequestError } from './shared/ui/RequestError';
import { readTeamJson, write } from './shared/api/http';
import { useTeamAction, useTeamQuery } from './shared/api/useTeamRequests';

type Access = { accountId: string; active: boolean; checkSession: () => void };
type Report = { day: string; currentDailyLimit: number; total: number; features: {
  feature: keyof typeof kinds; operation: 'GENERATION' | 'TRANSCRIPTION'; calls: number;
}[] };

export function AiUsagePanel({ active, checkSession }: Access) {
  const [date, setDate] = useState('');
  const read = useCallback((signal: AbortSignal) => readTeamJson<Report>(
    '/api/operator/ai-usage' + (date ? '?date=' + encodeURIComponent(date) : ''), signal), [date]);
  const query = useTeamQuery(read, active, checkSession);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  return <section className="team-card catalog-panel" aria-label="AI 호출 통계">
    <h2>AI 호출 통계</h2>
    <div className="meeting-fields"><label>조회일 (서울 기준) <input type="date" value={date || data?.day || ''}
      onChange={e => setDate(e.target.value)} /></label></div>
    <button className="team-text-button" disabled={query.checking} onClick={query.reload}>통계 새로고침</button>
    {query.result.kind === 'error' && <RequestError error={query.result.error} />}
    {data && <><p><strong>{data.day} · 총 {data.total}회</strong> · 현재 하루 한도 {data.currentDailyLimit}회</p>
      <p>전사와 초안 생성은 각각 1회입니다. 공급자 오류가 난 호출도 집계합니다.</p>
      {data.features.length ? <ul className="meeting-preparations catalog-items">{data.features.map(row =>
        <li key={row.feature + row.operation}><strong>{kinds[row.feature]} · {row.operation === 'GENERATION' ? '초안 생성' : '음성 전사'}</strong>
          <div><progress aria-label={kinds[row.feature] + ' 호출 비중'} value={row.calls} max={data.total} /> {row.calls}회</div>
        </li>)}</ul> : <p>이 날짜에 집계된 호출이 없어요.</p>}</>}
  </section>;
}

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
