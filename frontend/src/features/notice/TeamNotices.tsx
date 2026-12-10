import { useCallback, useEffect, useRef, useState } from 'react';
import { CatalogMore, CatalogStatus } from '../meeting/AttachmentPanel';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { NoticeComposer } from './NoticeComposer';
import { cancelNotice, listNotices } from './noticeApi';
import type { NoticeDispatch } from './noticeApi';
import { TeamApiError } from '../../shared/api/http';
import type { TeamMember } from '../team/teamApi';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamAction } from '../../shared/api/useTeamRequests';

const kindLabels = { DIRECT: '선택 멤버', TEAM: '팀 전체', ABSENT_MINUTES: '불참 안내',
  SCHEDULE_UPDATE: '일정 자동 안내', PREPARATION: '준비·담당 자동 안내' };

export function TeamNotices({ teamId, accountId, members, verified, checkSession }: {
  teamId: string; accountId: string; members: TeamMember[]; verified: boolean; checkSession: () => void;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) => listNotices(teamId, cursor, signal), [teamId]);
  const catalog = useCatalog(read, true, checkSession);
  const action = useTeamAction(checkSession);
  const [pending, setPending] = useState<NoticeDispatch | null>(null);
  const [message, setMessage] = useState('');
  const heading = useRef<HTMLHeadingElement>(null);
  const fragment = window.location.hash;
  useEffect(() => {
    if (verified && fragment === '#team-notices') heading.current?.focus();
  }, [verified, fragment]);

  return <section className="team-card catalog-panel" aria-labelledby="team-notices">
    <h2 id="team-notices" ref={heading} tabIndex={-1}>공지 내역</h2>
    <NoticeComposer teamId={teamId} accountId={accountId} members={members} verified={verified}
      checkSession={checkSession} onSent={catalog.reload} />
    <CatalogStatus catalog={catalog} empty="보내거나 예약한 공지가 없어요." />
    <ul className="meeting-preparations catalog-items">
      {catalog.data?.items.map(item => <li key={item.id} className="notice-row">
        <strong>{item.title}</strong>
        <p className="team-meta">{kindLabels[item.kind]} · <SeoulDate value={item.deliverAt} /></p>
        <p className="team-meta">{item.status === 'PENDING' ? '발송 대기' : item.status === 'CANCELED' ? '예약 취소'
          : `알림함 발송 · ${item.recipientCount}명`}</p>
        {item.status === 'PENDING' && <button className="team-text-button" type="button"
          disabled={!verified || action.busy || catalog.checking} onClick={() => {
            action.setError(null);
            setMessage('');
            setPending(item);
          }}>예약 취소</button>}
      </li>)}
    </ul>
    <div className="team-actions">
      <CatalogMore catalog={catalog} />
      <button className="team-text-button" type="button" disabled={catalog.checking || action.busy}
        onClick={catalog.reload}>공지 내역 새로고침</button>
    </div>
    {pending && <ConfirmationDialog title="예약 공지를 취소할까요?" description={pending.title}
      button="예약 취소 확정" close={() => setPending(null)} busy={action.busy} error={action.error}
      confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          try {
            await cancelNotice(teamId, pending.id, accountId, signal);
            if (signal.aborted) return;
            setMessage('예약을 취소했어요.');
            setPending(null);
            catalog.reload();
            requestAnimationFrame(() => heading.current?.focus());
          } catch (error) {
            if (!signal.aborted && error instanceof TeamApiError && error.status === 409) {
              setPending(null);
              catalog.reload();
            }
            throw error;
          }
        });
      }} />}
    {!pending && <RequestError error={action.error} />}
    {message && <p role="status" className="team-message">{message}</p>}
  </section>;
}
