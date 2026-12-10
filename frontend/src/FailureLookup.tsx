import { useId, useState } from 'react';
import { readTeamJson, TeamApiError, teamErrorMessage } from './shared/api/http';
import { useTeamAction } from './shared/api/useTeamRequests';

export function FailureLookup({ active, checkSession, onIncident }: {
  active: boolean; checkSession: () => void; onIncident?: (id: string) => void;
}) {
  const input = useId();
  const [reference, setReference] = useState('');
  const [result, setResult] = useState('');
  const action = useTeamAction(checkSession);
  return <form className="meeting-fields" onSubmit={event => {
    event.preventDefault();
    const id = encodeURIComponent(reference.trim());
    setResult('');
    void action.run(async signal => {
      if (onIncident) {
        const data = await readTeamJson<{ incident: { id: string } }>('/api/operator/incidents/by-request/' + id, signal);
        if (!signal.aborted) onIncident(data.incident.id);
      } else {
        const data = await readTeamJson<{ recovered: boolean }>('/api/support/meeting-failures/' + id, signal);
        if (!signal.aborted) setResult(data.recovered ? '장애 복구를 확인했어요. 회차의 저장 결과를 확인해 주세요.' : '장애를 접수했어요.');
      }
    });
  }}>
    <label htmlFor={input}>회차 저장 요청 번호</label>
    <input id={input} value={reference} required disabled={!active || action.busy}
      pattern="[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
      onChange={event => { setReference(event.target.value); setResult(''); action.setError(null); }} />
    <button className="team-secondary" disabled={!active || action.busy}>처리 상태 조회</button>
    {action.error != null && <p role="alert">{action.error instanceof TeamApiError && action.error.status === 404
      ? '아직 조회할 수 없어요. 번호를 확인하고 잠시 후 다시 조회해 주세요.' : teamErrorMessage(action.error)}</p>}
    {result && <p role="status">{result}</p>}
  </form>;
}
