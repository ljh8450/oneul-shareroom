import { FailureLookup } from './FailureLookup';
import { useCallback, useId, useState } from 'react';
import { CatalogMore, CatalogStatus } from './features/meeting/AttachmentPanel';
import { ConfirmationDialog } from './shared/ui/ConfirmationDialog';
import { SeoulDate } from './shared/ui/SeoulDate';
import { RequestError } from './shared/ui/RequestError';
import { closeIncident, getIncident, getTicketIncident, incidentComponents, incidentImpacts, incidentKinds,
  incidentStates, listIncidents, promoteIncident, retryIncident } from './incidentApi';
import type { Incident, IncidentClass } from './incidentApi';
import { useCatalog } from './shared/api/useCatalog';
import { useTeamAction, useTeamQuery } from './shared/api/useTeamRequests';

type Props = { accountId: string; active: boolean; checkSession: () => void };
const actionLabels: Record<string, string> = {
  ...incidentStates, TICKET_PROMOTED: '문의 승격', MONITOR_DETECTED: '외부 감시 탐지', MONITOR_RECOVERED: '외부 감시 회복',
  RECOVERY_CONFIRMED: '복구 확인', RECONCILIATION_REQUESTED: '결과 재대조 요청', RETRY_REQUESTED: '등록 재시도 요청',
  ISSUE_REQUEST_STARTED: '등록 요청 시작', RECONCILIATION_STARTED: '결과 대조 시작', LEASE_EXPIRED: '중단된 등록 작업 확인',
};

function IncidentSummary({ incident }: { incident: Incident }) {
  return <>
    <p>{incident.environment} · {incidentKinds[incident.kind]} · {incidentComponents[incident.component]} · {incidentImpacts[incident.impact]}</p>
    <p className="team-meta" role="status">{incidentStates[incident.state]} · {incident.recoveredAt ? '복구 확인' : '조사 중'}</p>
    <p className="team-meta">탐지 · <SeoulDate value={incident.detectedAt} />
      {incident.recoveredAt && <> · 복구 <SeoulDate value={incident.recoveredAt} /></>}
    </p>
    {incident.githubNumber && incident.githubUrl && <a href={incident.githubUrl} target="_blank" rel="noopener noreferrer"
      className="team-text-link">GitHub 이슈 #{incident.githubNumber} ↗</a>}
    {incident.errorCode && <p className="team-meta">등록 결과 · {incident.errorCode}</p>}
  </>;
}

function IncidentChoice<T extends string>({ label, values, value, change }: {
  label: string; values: Record<T, string>; value: T; change: (value: T) => void;
}) {
  const id = useId();
  return <div className="meeting-field"><label htmlFor={id}>{label}</label>
    <select id={id} value={value} onChange={event => change(event.target.value as T)}>
      {Object.entries<string>(values).map(([key, text]) => <option key={key} value={key}>{text}</option>)}
    </select></div>;
}

export function TicketIncidentPanel({ id, accountId, active, checkSession }: Props & { id: string }) {
  const read = useCallback((signal: AbortSignal) => getTicketIncident(id, signal), [id]);
  const query = useTeamQuery(read, active, checkSession, true);
  const action = useTeamAction(checkSession);
  const [review, setReview] = useState(false);
  const [fields, setFields] = useState<IncidentClass>({ kind: 'REQUEST_FAILURE', component: 'WEB', impact: 'SINGLE_CASE' });
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  const busy = !active || query.checking || action.busy;
  return <section className="catalog-panel" aria-label="GitHub 이슈 연결">
    <h3>GitHub 이슈 연결</h3>
    {data?.incident && <IncidentSummary incident={data.incident} />}
    {data && !data.incident && <form className="meeting-editor" onSubmit={event => { event.preventDefault(); setReview(true); }}>
      <fieldset className="meeting-plain meeting-fields" disabled={busy || review}>
        <IncidentChoice label="장애 유형" values={incidentKinds} value={fields.kind} change={kind => setFields({ ...fields, kind })} />
        <IncidentChoice label="구성 요소" values={incidentComponents} value={fields.component}
          change={component => setFields({ ...fields, component })} />
        <IncidentChoice label="영향 범위" values={incidentImpacts} value={fields.impact} change={impact => setFields({ ...fields, impact })} />
        <div className="team-actions"><button className="team-secondary">GitHub 이슈 만들기</button></div>
      </fieldset>
    </form>}
    {review && <ConfirmationDialog title="GitHub 이슈 등록을 요청할까요?" description={
      `${incidentKinds[fields.kind]} · ${incidentComponents[fields.component]} · ${incidentImpacts[fields.impact]}에 환경, 탐지 시각과 추적 키를 더해 지정 저장소에 등록합니다.`
    } button="등록 요청" error={action.error} destructive={false} busy={busy} close={() => setReview(false)}
      confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          const saved = await promoteIncident(id, accountId, fields, signal);
          if (signal.aborted) return;
          query.update(() => saved);
          setReview(false);
        });
      }} />}
    <RequestError error={query.result.kind === 'error' ? query.result.error
      : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null} />
    <button className="team-text-button" type="button" disabled={busy} onClick={query.reload}>이슈 연결 상태 새로고침</button>
  </section>;
}

export function IncidentConsole(props: Props & { initialSelection?: string }) {
  const catalog = useCatalog(listIncidents, props.active, props.checkSession);
  const [selected, setSelected] = useState<string | null>(props.initialSelection ?? null);
  const detail = selected && <IncidentDetail key={selected} {...props} id={selected} onChange={catalog.reload} />;
  return <>
    {props.initialSelection && detail}
    <section className="team-card catalog-panel" aria-label="장애 기록">
      <h2>장애 기록</h2>
      <FailureLookup key={props.accountId} checkSession={props.checkSession} active={props.active} onIncident={setSelected} />
      <CatalogStatus catalog={catalog} empty="기록된 장애가 없어요." />
      <ul className="meeting-preparations catalog-items">
        {catalog.data?.items.map(incident => <li className="notice-heading" key={incident.id}>
          <div><strong>{incidentKinds[incident.kind]} · {incidentComponents[incident.component]}</strong>
            <p className="team-meta">{incident.environment} · {incidentStates[incident.state]}
              {incident.recoveredAt && ' · 복구 확인'}</p></div>
          <button className="team-secondary" type="button" aria-pressed={selected === incident.id}
            onClick={() => setSelected(incident.id)}>장애 열기</button>
        </li>)}
      </ul>
      <div className="team-actions"><CatalogMore catalog={catalog} />
        <button className="team-text-button" type="button" disabled={catalog.checking} onClick={catalog.reload}>장애 목록 새로고침</button></div>
    </section>
    {!props.initialSelection && detail}
  </>;
}

function IncidentDetail({ id, accountId, active, checkSession, onChange }: Props & { id: string; onChange: () => void }) {
  const read = useCallback((signal: AbortSignal) => getIncident(id, signal), [id]);
  const query = useTeamQuery(read, active, checkSession, true);
  const action = useTeamAction(checkSession);
  const [confirmRecovery, setConfirmRecovery] = useState(false);
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  const busy = !active || query.checking || action.busy;
  return <section className="team-card catalog-panel" aria-label="장애 상세">
    <h2>장애 상세</h2>
    {data && <>
      <IncidentSummary incident={data.incident} />
      <div className="team-actions">
        {(data.incident.state === 'BLOCKED' || data.incident.state === 'MANUAL') && <button type="button" className="team-secondary"
          disabled={busy} onClick={() => void action.run(async signal => {
            await retryIncident(id, accountId, signal);
            if (signal.aborted) return;
            query.reload();
            onChange();
          })}>{data.incident.state === 'MANUAL' ? '등록 결과 다시 대조' : '이슈 등록 재시도'}</button>}
        {!data.incident.recoveredAt && <button type="button" className="team-secondary" disabled={busy} onClick={() => {
          action.setError(null);
          setConfirmRecovery(true);
        }}>복구 확인</button>}
        <button type="button" className="team-text-button" disabled={busy} onClick={query.reload}>조치 이력 새로고침</button>
      </div>
      <h3>조치 이력</h3>
      <ul className="meeting-preparations catalog-items" aria-label="장애 조치 이력">
        {data.actions.map((entry, index) => <li key={entry.at + '-' + index}>
          <strong>{actionLabels[entry.action] ?? entry.action}</strong>
          <p className="team-meta"><SeoulDate value={entry.at} />{entry.errorCode && ` · ${entry.errorCode}`}</p>
        </li>)}
      </ul>
    </>}
    {confirmRecovery && <ConfirmationDialog title="복구를 기록할까요?" description="복구 확인 시각을 남깁니다. 기존 이슈 링크는 장애 이력에서 계속 열 수 있어요."
      button="복구 기록" destructive={false} busy={busy} error={action.error} close={() => setConfirmRecovery(false)}
      confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          await closeIncident(id, accountId, signal);
          if (signal.aborted) return;
          setConfirmRecovery(false);
          query.reload();
          onChange();
        });
      }} />}
    {!confirmRecovery && <RequestError error={action.error} />}
    {query.result.kind === 'error' && <><RequestError error={query.result.error} />
      <button type="button" className="team-text-button" disabled={busy} onClick={query.reload}>상세 다시 불러오기</button></>}
    {query.result.kind === 'ready' && query.result.refreshFailure && <><RequestError error={query.result.refreshFailure.error} />
      <button type="button" className="team-text-button" disabled={busy} onClick={query.reload}>상세 다시 불러오기</button></>}
  </section>;
}
