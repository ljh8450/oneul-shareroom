import { useCallback, useState } from 'react';
import { RequestError } from '../../shared/ui/RequestError';
import { readTeamJson, write } from '../../shared/api/http';
import { teamApiPath } from '../team/teamApi';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

const options = {
  sendScheduleChanges: '확정 일정 변경·취소',
  includeRolePreparationInReminder: '시작 10분 전 역할별 준비',
  notifyAssigneesAfterCloseout: '회의 뒤 담당 지정',
} as const;
type Choice = keyof typeof options;
const keys = Object.keys(options) as Choice[];
type Choices = Record<Choice, boolean>;
type Role = 'LEADER' | 'MEMBER';
type Scope = 'ALL' | Role;
const scopes: Record<Scope, string> = { ALL: '팀 전체', LEADER: '팀장만', MEMBER: '멤버만' };
type Policy = Choices & { scope: Scope };
type Settings = { policy: Policy; preferences: Choices };

export function TeamNoticeSettings({ teamId, accountId, role, active, checkSession }: {
  teamId: string; accountId: string; role: Role; active: boolean; checkSession: () => void;
}) {
  const base = teamApiPath(teamId);
  const mine = base + '/notice-preferences/me';
  const read = useCallback((signal: AbortSignal) => readTeamJson<Settings>(mine, signal), [mine]);
  const query = useTeamQuery(read, active, checkSession);
  const action = useTeamAction(checkSession);
  const [teamDraft, setTeamDraft] = useState<Partial<Policy>>({});
  const [myDraft, setMyDraft] = useState<Partial<Choices>>({});
  const [message, setMessage] = useState('');
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const disabled = !active || query.checking || action.busy;

  function save(team: boolean) {
    if (!data || disabled) return;
    void action.run(async signal => {
      const body = team ? { ...data.policy, ...teamDraft } : { ...data.preferences, ...myDraft };
      const response = await write(team ? base + '/notice-policy' : mine, accountId, signal, {
        method: 'PUT', body: JSON.stringify(body),
      });
      if (team) {
        const policy: Policy = await response.json();
        if (signal.aborted) return;
        query.update(previous => ({ ...previous, policy }));
        setTeamDraft({});
      } else {
        const saved: Settings = await response.json();
        if (signal.aborted) return;
        query.update(() => saved);
        setMyDraft({});
      }
      setMessage(team ? '팀 안내 정책을 저장했어요.' : '내 수신 설정을 저장했어요.');
    });
  }
  const policy = data && { ...data.policy, ...teamDraft };
  const scopeApplies = data?.policy.scope === 'ALL' || data?.policy.scope === role;
  return <section className="team-card catalog-panel team-auto-notice" aria-label="팀 자동 안내">
    <h2>팀 자동 안내</h2>
    {query.result.kind === 'loading' && <p role="status">안내 설정을 확인하고 있어요.</p>}
    {query.result.kind === 'error' && <><RequestError error={query.result.error}/><button onClick={query.reload}>다시 확인</button></>}
    {data && policy && <>
      {role === 'LEADER' && <form aria-label="팀 안내 정책" onSubmit={event => { event.preventDefault(); save(true); }}>
        <fieldset disabled={disabled}><legend>팀 안내 정책</legend>
          <label>적용 범위 <select value={policy.scope} onChange={event => setTeamDraft({ ...teamDraft, scope: event.target.value as Scope })}>
            {Object.entries(scopes).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select></label>
          {keys.map(key => <p className="notice-pref-row" key={key}><label><input type="checkbox" checked={policy[key]}
            onChange={event => setTeamDraft({ ...teamDraft, [key]: event.target.checked })}/> {options[key]}</label></p>)}
          <button className="team-secondary" disabled={!Object.keys(teamDraft).length}>팀 정책 저장</button>
        </fieldset>
      </form>}
      <form aria-label="내 자동 안내" onSubmit={event => { event.preventDefault(); save(false); }}>
        <fieldset disabled={disabled}><legend>내 자동 안내</legend>
          <p>선택한 안내는 알림함과 푸시를 켠 기기에서 받습니다.</p>
          <p className="team-meta">팀 적용 범위 · {scopes[data.policy.scope]}</p>
          {keys.map(key => <p className="notice-pref-row" key={key}><label><input type="checkbox" checked={myDraft[key] ?? data.preferences[key]}
            onChange={event => setMyDraft({ ...myDraft, [key]: event.target.checked })}/> {options[key]}</label>
            <small className="team-meta"> · {!data.policy[key] ? '팀 정책 꺼짐' : !scopeApplies ? '적용 범위 밖'
              : data.preferences[key] ? '수신 중' : '수신 꺼짐'}</small></p>)}
          <button className="team-secondary" disabled={!Object.keys(myDraft).length}>내 수신 설정 저장</button>
        </fieldset>
      </form>
      <a className="team-text-link" href="/notifications">이 기기의 푸시 설정</a>
    </>}
    {message && <p role="status">{message}</p>}<RequestError error={action.error}/>
  </section>;
}
