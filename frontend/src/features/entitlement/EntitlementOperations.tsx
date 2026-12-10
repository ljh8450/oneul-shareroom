import { useCallback, useId, useState } from 'react';
import { fromInputTime, toInputTime } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { getOperatorPlan, getOperatorTeams, getUsage, plans, setOperatorPlan } from './entitlementApi';
import type { PlanSettings, TeamEntitlement } from './entitlementApi';
import { EntitlementSummary, featureKeys, planFeatures } from './TeamEntitlement';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

type Access = { accountId: string; active: boolean; checkSession: () => void };
const defaults: Record<PlanSettings['plan'], Pick<PlanSettings,
  'historyDepth' | 'searchEnabled' | 'versionHistoryEnabled' | 'auditHistoryEnabled'>> = {
    FREE: { historyDepth: 3, searchEnabled: false, versionHistoryEnabled: false, auditHistoryEnabled: false },
    PAID: { historyDepth: null, searchEnabled: true, versionHistoryEnabled: true, auditHistoryEnabled: true },
    PILOT: { historyDepth: null, searchEnabled: true, versionHistoryEnabled: true, auditHistoryEnabled: true },
};
const metrics: Record<string, string> = {
  MEETING_FINALIZED: '회차 마무리', SOURCE_OPENED: '원문 열기', PREPARATION_CAPTURED: '준비 담기',
  PREPARATION_STARTED: '준비 시작', TODAY_OPENED: '오늘 화면 재방문', MATERIAL_REUSED: '다음 회차에 원문 재사용',
};

export function EntitlementOperations(props: Access) {
  const teamField = useId();
  const [selected, setSelected] = useState('');
  const teams = useTeamQuery(getOperatorTeams, props.active, props.checkSession);
  const items = teams.result.kind === 'ready' ? teams.result.data.items : [];
  const selectedId = items.some(item => item.teamId === selected) ? selected : items[0]?.teamId;
  return <section className="team-card">
    <h2>팀 이용 범위와 사용 지표</h2>
    {teams.loading && <p role="status">담당 팀을 불러오고 있어요.</p>}
    {teams.result.kind === 'error' && <RequestError error={teams.result.error} />}
    {!!items.length && <div className="meeting-fields"><label htmlFor={teamField}>담당 팀</label>
      <select id={teamField} value={selectedId} disabled={teams.checking} onChange={event => setSelected(event.target.value)}>
        {items.map(item => <option key={item.teamId} value={item.teamId}>{item.name}</option>)}
      </select>
    </div>}
    {selectedId && <ScopedTeam key={selectedId} teamId={selectedId} {...props} />}
  </section>;
}

function ScopedTeam({ teamId, ...access }: Access & { teamId: string }) {
  const read = useCallback((signal: AbortSignal) => getOperatorPlan(teamId, signal), [teamId]);
  const settings = useTeamQuery(read, access.active, access.checkSession);
  return <>
    {settings.loading && <p role="status">이용 범위를 불러오고 있어요.</p>}
    {settings.result.kind === 'error' && <RequestError error={settings.result.error} />}
    {settings.result.kind === 'ready' && <SettingsForm teamId={teamId} {...access}
      configured={settings.result.data.configured ?? settings.result.data.effective} effective={settings.result.data.effective}
      save={(configured, effective) => settings.update(() => ({ configured, effective }))} />}
    <UsageReport teamId={teamId} {...access} />
  </>;
}

function SettingsForm({ teamId, accountId, active, checkSession, configured, effective, save }:
    Access & { teamId: string; configured: PlanSettings; effective: TeamEntitlement;
      save: (configured: PlanSettings, effective: TeamEntitlement) => void }) {
  const [draft, setDraft] = useState(configured);
  const [saved, setSaved] = useState(false);
  const action = useTeamAction(checkSession);
  const planField = useId();
  function edit(change: Partial<PlanSettings>) {
    setDraft(previous => ({ ...previous, ...change }));
    setSaved(false);
  }
  return <div className="meeting-summary-block">
    <EntitlementSummary access={effective} />
    <form className="meeting-fields meeting-editor" onSubmit={event => {
      event.preventDefault();
      setSaved(false);
      const { plan, validUntil, historyDepth, searchEnabled, versionHistoryEnabled, auditHistoryEnabled, metricsEnabled } = draft;
      const body = { plan, validUntil, historyDepth, searchEnabled, versionHistoryEnabled, auditHistoryEnabled, metricsEnabled };
      void action.run(async signal => {
        const value = await setOperatorPlan(teamId, accountId, body, signal);
        if (signal.aborted) return;
        save(body, value);
        setSaved(true);
      });
    }}>
      <fieldset className="entitlement-fields" disabled={!active || action.busy}>
        <legend>이용 범위 설정</legend>
        <div className="meeting-field">
          <label htmlFor={planField}>이용 등급</label>
          <select id={planField} value={draft.plan} onChange={event => {
            const plan = event.target.value as PlanSettings['plan'];
            edit({ plan, ...defaults[plan] });
          }}>
            {Object.entries(plans).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </div>
        <label>만료 시각 (서울 기준)<input type="datetime-local" value={toInputTime(draft.validUntil)}
          onChange={event => edit({ validUntil: fromInputTime(event.target.value) })} /></label>
        <label>표시할 마무리·취소 회차 수 (빈칸은 전체)<input type="number" min="0" max="2147483647" step="1"
          value={draft.historyDepth ?? ''} onChange={event => edit({
            historyDepth: event.target.value === '' ? null : event.target.valueAsNumber,
          })} /></label>
        {featureKeys.map(key => <label className="support-check" key={key}>
          <input type="checkbox" checked={draft[key]} onChange={event => edit({ [key]: event.target.checked })} />
          {key === 'metricsEnabled' ? '팀과 합의한 사용 지표 수집' : planFeatures[key]}
        </label>)}
        <button type="submit" className="team-primary">이용 범위 저장</button>
      </fieldset>
    </form>
    <RequestError error={action.error} />
    {saved && <p className="team-message" role="status">팀 이용 범위를 저장했어요.</p>}
  </div>;
}

function UsageReport({ teamId, active, checkSession }: Access & { teamId: string }) {
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [dates, setDates] = useState({ from: '', to: '' });
  const read = useCallback((signal: AbortSignal) => getUsage(teamId, dates.from, dates.to, signal), [teamId, dates]);
  const report = useTeamQuery(read, active, checkSession);
  const items = report.result.kind === 'ready' ? report.result.data.items : [];
  return <div className="meeting-summary-block">
    <h3>사용 지표</h3>
    <form className="meeting-fields meeting-editor" onSubmit={event => {
      event.preventDefault();
      setDates({ from, to });
    }}>
      <label>시작일<input type="date" value={from} max={to || undefined} onChange={event => setFrom(event.target.value)} /></label>
      <label>종료일<input type="date" value={to} min={from || undefined} onChange={event => setTo(event.target.value)} /></label>
      <p className="team-meta">서울 기준으로 최근 14일을 표시해요. 최대 20일까지 조회할 수 있어요.</p>
      <button type="submit" className="team-secondary" disabled={!active || report.checking}>지표 조회</button>
    </form>
    {report.result.kind === 'error' && <RequestError error={report.result.error} />}
    {report.result.kind === 'ready' && (items.length ? <dl className="support-diagnostics">
      {items.map(item => <div key={item.date + item.metric}>
        <dt>{item.date} · {metrics[item.metric]}</dt><dd>{item.count}건</dd>
      </div>)}
    </dl> : <p className="team-meta">기간 내에 수집한 지표가 없어요.</p>)}
  </div>;
}
