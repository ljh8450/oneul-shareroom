import { useCallback, useState } from 'react';
import { CatalogMore, CatalogStatus } from '../meeting/AttachmentPanel';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { listReviews, resolveReview, reviewReasons } from './supportApi';
import { meetingPath } from '../../teamEntry';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamAction } from '../../shared/api/useTeamRequests';

export function LeaderReviews({ teamId, accountId, verified, checkSession }: {
  teamId: string; accountId: string; verified: boolean; checkSession: () => void;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) => listReviews(teamId, cursor, signal), [teamId]);
  const catalog = useCatalog(read, true, checkSession);
  const action = useTeamAction(checkSession);
  const [message, setMessage] = useState('');
  return <section className="team-card catalog-panel" aria-label="팀장 확인 요청">
    <h2>팀장 확인 요청</h2>
    <CatalogStatus catalog={catalog} empty="받은 확인 요청이 없어요." />
    <ul className="meeting-preparations catalog-items">
      {catalog.data?.items.map(request => <li key={request.id}>
        <strong>{reviewReasons[request.reason]} · {request.status === 'RESOLVED' ? '완료' : '확인 대기'}</strong>
        <p className="meeting-summary">{request.message}</p>
        <p className="team-meta"><SeoulDate value={request.resolvedAt ?? request.createdAt} /></p>
        <div className="team-actions">
          <a className="team-text-link" href={meetingPath(teamId, request.meetingId)}>관련 회차 열기</a>
          {request.status === 'OPEN' && <button className="team-secondary" type="button"
            disabled={!verified || catalog.checking || action.busy} onClick={() => {
              setMessage('');
              void action.run(async signal => {
                await resolveReview(teamId, request.id, accountId, signal);
                if (signal.aborted) return;
                setMessage('확인 요청을 완료했어요.');
                catalog.reload();
              });
            }}>확인 완료</button>}
        </div>
      </li>)}
    </ul>
    <CatalogMore catalog={catalog} />
    <RequestError error={action.error} />
    {message && <p role="status" className="team-message">{message}</p>}
  </section>;
}
