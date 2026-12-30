import { AnalyticsSettings } from './AnalyticsConsent';
import { clearAccountSketches } from '../ai/sketchStorage';
import { useRef, useState } from 'react';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { teamPath } from '../../teamEntry';
import { readTeamJson, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

const path = '/api/me/data-requests';
const states = {
  PENDING: '삭제 확인 대기', BLOCKED: '팀장 위임 필요', READY: '다운로드 가능',
  COMPLETED: '삭제 완료', EXPIRED: '다운로드 만료', REVOKED: '다운로드 회수',
};
type Kind = 'EXPORT' | 'DELETE';
type DataRequest = {
  id: string; kind: Kind; status: keyof typeof states; requestedAt: string; updatedAt: string;
  downloadExpiresAt: string | null; blockingTeams: { teamId: string; name: string }[];
};
type RequestList = { items: DataRequest[] };
const read = (signal: AbortSignal) => readTeamJson<RequestList>(path, signal);

export function DataSettings({ accountId, active, checkSession, accountDeleted }: {
  accountId: string; active: boolean; checkSession: () => void; accountDeleted: () => void;
}) {
  const requestKeys = useRef(new Map<Kind, string>());
  const query = useTeamQuery(read, active, checkSession, true);
  const action = useTeamAction(checkSession);
  const [confirming, setConfirming] = useState<DataRequest | null>(null);
  const [notice, setNotice] = useState('');
  const items = query.result.kind === 'ready' ? query.result.data.items : [];
  const canWrite = active && query.result.kind === 'ready' && !query.checking && !action.busy;

  function show(item: DataRequest) {
    query.update(previous => ({ items: [item, ...previous.items.filter(other => other.id !== item.id)].slice(0, 50) }));
  }

  function create(kind: Kind) {
    setNotice('');
    const key = requestKeys.current.get(kind) ?? crypto.randomUUID();
    requestKeys.current.set(kind, key);
    void action.run(async signal => {
      const response = await write(path, accountId, signal, {
        method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ kind }),
      });
      const result: DataRequest = await response.json();
      if (signal.aborted) return;
      requestKeys.current.delete(kind);
      show(result);
      setNotice(kind === 'EXPORT' ? '내보내기가 준비됐어요.' : '삭제 요청을 저장했어요.');
    });
  }

  function revoke(item: DataRequest) {
    setNotice('');
    void action.run(async signal => {
      await write(path + '/' + item.id + '/download', accountId, signal, { method: 'DELETE' });
      if (signal.aborted) return;
      show({ ...item, status: 'REVOKED' });
      setNotice('다운로드를 회수했어요.');
    });
  }

  return <section className="team-card" aria-labelledby="data-settings-heading">
    <h2 id="data-settings-heading">내 데이터</h2>
    <AnalyticsSettings />
    <p className="team-meta">개인 기록과 지금 열 수 있는 내 첨부를 ZIP 파일로 받아요. 요청 후 24시간 동안 다운로드할 수 있어요.</p>
    <div className="team-actions">
      <button className="team-primary" type="button" disabled={!canWrite} onClick={() => create('EXPORT')}>내보내기 요청</button>
      <button className="team-secondary" type="button" disabled={!canWrite} onClick={() => create('DELETE')}>계정 삭제 요청</button>
    </div>
    {query.loading && <p role="status">요청 내역을 불러오고 있어요.</p>}
    {query.result.kind === 'error' && <RequestError error={query.result.error} />}
    {query.result.kind === 'ready' && <RequestError error={query.result.refreshFailure?.error} />}
    {!confirming && <RequestError error={action.error} />}
    {notice && <p className="team-message" role="status">{notice}</p>}
    {!!items.length && <ul className="meeting-preparations catalog-items">
      {items.map(item => <li key={item.id}>
        <strong>{item.kind === 'EXPORT' ? '내보내기' : '계정 삭제'} · {states[item.status]}</strong>
        <p className="team-meta">요청일 · <SeoulDate value={item.requestedAt} /></p>
        {item.status === 'READY' && <div className="team-actions">
          <a className="team-text-link" href={path + '/' + item.id + '/download'} download>ZIP 다운로드</a>
          <button className="team-text-button" type="button" disabled={!canWrite} onClick={() => revoke(item)}>다운로드 회수</button>
          {item.downloadExpiresAt && <span className="team-meta"><SeoulDate value={item.downloadExpiresAt} />까지</span>}
        </div>}
        {item.status === 'BLOCKED' && <>
          <p>팀장을 위임한 뒤 이 화면에서 상태를 새로 확인하세요.</p>
          <ul>{item.blockingTeams.map(team => <li key={team.teamId}>
            <a className="team-text-link" href={teamPath(team.teamId) + '#team-settings'}>{team.name} 설정 열기</a>
          </li>)}</ul>
        </>}
        {item.status === 'PENDING' && <button className="team-danger" type="button" disabled={!canWrite}
          onClick={() => { action.setError(null); setNotice(''); setConfirming(item); }}>삭제 확인</button>}
      </li>)}
    </ul>}
    <button className="team-text-button" type="button" disabled={!active || query.checking} onClick={query.reload}>
      요청 상태 새로고침
    </button>
    {confirming && <ConfirmationDialog title="계정을 삭제할까요?"
      description={<>개인 기록과 첨부가 삭제되고 모든 기기에서 로그아웃돼요. 회차에 올린 첨부와 팀 기록은 팀에 남아요.<br />
        삭제가 완료되면 이 브라우저에 저장한 내 필기와 사진 초안도 지워요.
        저장소 접근이 차단됐거나 다른 기기나 브라우저에 저장한 초안은 남을 수 있어요.</>}
      button="계정 영구 삭제" busy={action.busy} error={action.error} close={() => setConfirming(null)}
      confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          const response = await write(path + '/' + confirming.id + '/confirm', accountId, signal, { method: 'POST' });
          const result: DataRequest = await response.json();
          if (result.kind !== 'DELETE' || result.id !== confirming.id) throw new Error('Unexpected deletion response.');
          if (result.status === 'COMPLETED') clearAccountSketches(accountId);
          if (signal.aborted) return;
          setConfirming(null);
          if (result.status === 'COMPLETED') accountDeleted();
          else show(result);
        });
      }} />}
  </section>;
}
