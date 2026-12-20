import { useCallback, useContext, useEffect, useRef, useState } from 'react';
import { RequestError } from '../../shared/ui/RequestError';
import { readTeamJson, write } from '../../shared/api/http';
import { teamApiPath } from '../team/teamApi';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { DeviceState } from '../push/devicePush';
import { ReminderDevice } from '../push/ReminderDevice';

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
  const [lastForm, setLastForm] = useState<'team' | 'mine'>();
  const device = useContext(DeviceState);
  const heading = useRef<HTMLHeadingElement>(null);
  const opened = useRef(false);
  const linked = location.hash === '#team-reminders';
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const disabled = !active || query.checking || action.busy;

  useEffect(() => {
    if (!linked) opened.current = false;
    if (!linked || opened.current || !active || query.checking || !heading.current) return;
    opened.current = true;
    heading.current.focus({ preventScroll: true });
    requestAnimationFrame(() => {
      if (heading.current === document.activeElement) heading.current?.scrollIntoView({ block: 'start' });
    });
  }, [linked, active, query.checking]);

  function edited() {
    setLastForm(undefined);
    action.setError(null);
  }

  function save(team: boolean) {
    if (!data || disabled) return;
    setLastForm(team ? 'team' : 'mine');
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
    });
  }
  const policy = data && { ...data.policy, ...teamDraft };
  const scopeApplies = data?.policy.scope === 'ALL' || data?.policy.scope === role;
  const changed = (key: Choice) => myDraft[key] != null && myDraft[key] !== data?.preferences[key];
  const policyChanged = policy && data && (policy.scope !== data.policy.scope
    || keys.some(key => policy[key] !== data.policy[key]));
  const receiving = keys.filter(key => scopeApplies && data?.policy[key] && data.preferences[key]);
  const feedback = (form: 'team' | 'mine') => lastForm === form && !action.busy && (action.error != null
    ? <RequestError error={action.error} />
    : <p role="status">{form === 'team' ? '팀 안내 정책을 저장했어요.' : '내 수신 설정을 저장했어요.'}</p>);
  return <section className="team-card catalog-panel team-auto-notice" aria-label="팀 자동 안내">
    <h2 ref={heading} tabIndex={-1}>팀 자동 안내</h2>
    {query.result.kind === 'loading' && <p role="status">안내 설정을 확인하고 있어요.</p>}
    {query.result.kind === 'error' && <><RequestError error={query.result.error}/><button onClick={query.reload}>다시 확인</button></>}
    {data && policy && <>
      <p>팀 정책과 내 선택이 일치하면 알림함에 도착해요.</p>
      <ReminderDevice device={device} settingsLink="푸시 설정" />
      <div className="team-notice-forms">
      <form aria-label="내 자동 안내" onChange={edited} onSubmit={event => { event.preventDefault(); save(false); }}>
        <fieldset disabled={disabled}><legend>내 자동 안내</legend>
          <p className="team-meta">팀 적용 범위 · {scopes[data.policy.scope]}</p>
          <p className="team-meta">현재 받는 안내 {receiving.length}개{(!scopeApplies || keys.some(key => !data.policy[key]))
            && ' · 미리 선택한 안내는 팀 정책이 허용할 때 받아요.'}</p>
          {keys.map(key => <p className="notice-pref-row" key={key}>
            <label><input type="checkbox" checked={myDraft[key] ?? data.preferences[key] ?? false}
              aria-describedby={'notice-pref-' + key}
              onChange={event => setMyDraft({ ...myDraft, [key]: event.target.checked })}/> {options[key]}</label>
            <small id={'notice-pref-' + key} className="team-meta" data-enabled={!changed(key) && receiving.includes(key)}>
              · {changed(key) ? '저장 전' : !data.policy[key] ? '팀 정책 꺼짐' : !scopeApplies ? '적용 범위 밖'
                : data.preferences[key] ? '수신 중' : '수신 꺼짐'}</small>
          </p>)}
          <button className="team-primary" disabled={!keys.some(changed)}>내 수신 설정 저장</button>
          {feedback('mine')}
        </fieldset>
      </form>
      {role === 'LEADER' && <form aria-label="팀 안내 정책" onChange={edited} onSubmit={event => { event.preventDefault(); save(true); }}>
        <fieldset disabled={disabled}><legend>팀 안내 정책</legend>
          <p className="team-meta">팀에서 보낼 안내를 정하세요. 팀장도 알림을 받으려면 내 자동 안내에서 따로 선택하세요.</p>
          <label>적용 범위 <select value={policy.scope} onChange={event => setTeamDraft({ ...teamDraft, scope: event.target.value as Scope })}>
            {Object.entries(scopes).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select></label>
          {keys.map(key => <p className="notice-pref-row" key={key}><label><input type="checkbox" checked={policy[key] ?? false}
            onChange={event => setTeamDraft({ ...teamDraft, [key]: event.target.checked })}/> {options[key]}</label></p>)}
          <button className="team-secondary" disabled={!policyChanged}>팀 정책 저장</button>
          {feedback('team')}
        </fieldset>
      </form>}
      </div>
      <p className="team-meta">‘역할별 준비’와 회차 알림을 함께 켜면 10분 전 알림을 하나로 모아 보내요.</p>
      <p className="team-meta">‘회의 뒤 담당 지정’은 다음 회차 준비와 공개된 회의록에 내가 담당자로 지정됐을 때 받아요.</p>
    </>}
  </section>;
}
