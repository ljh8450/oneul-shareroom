import { Interactions } from './Interactions';
import { useMobileViews } from '../../shared/ui/useMobileViews';
import { MobileIcon } from '../../MobileIcon';
import { teamLabels } from '../team/teamLabels';
import { useCallback } from 'react';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { getInbox, markNoticeRead } from './noticeApi';
import type { InboxNotice } from './noticeApi';
import { meetingPath, navigateTo, notificationsPath, supportPath, teamPath } from '../../teamEntry';
import { TeamApiError } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

async function readPage(cursor: string | null, signal: AbortSignal) {
  const page = await getInbox(cursor, signal);
  const labels = page.items.length || cursor ? await teamLabels(signal) : new Map<string, string>();
  return { ...page, labels };
}

export function NoticeInbox({ accountId, active, checkSession }: {
  accountId: string; active: boolean; checkSession: () => void;
}) {
  const read = useCallback((signal: AbortSignal) => readPage(null, signal), []);
  const query = useTeamQuery(read, active, checkSession, true);
  const action = useTeamAction(checkSession);
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error
    : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const views = useMobileViews('전체');
  const busy = !active || query.checking || action.busy;

  async function open(item: InboxNotice, signal: AbortSignal) {
    try {
      const latest = await markNoticeRead(item.id, accountId, signal);
      if (signal.aborted) return;
      const path = latest.meetingId ? meetingPath(latest.teamId, latest.meetingId) : teamPath(latest.teamId);
      navigateTo(path + (latest.publicationId ? '#minutes-' + latest.publicationId : ''));
    } catch (error) {
      if (!signal.aborted && error instanceof TeamApiError && [403, 404].includes(error.status)) query.reload();
      throw error;
    }
  }

  return <section className="team-card catalog-panel" aria-labelledby="inbox-heading">
    <div className="inbox-title">
      <h1 id="inbox-heading">알림함</h1>
      <a className="support-entry inbox-support" href={supportPath} aria-label="고객센터 문의하기">
        <MobileIcon name="support" />문의하기
      </a>
    </div>
    <Interactions {...{accountId, active, checkSession}} />
    <h2>팀 공지와 일정</h2>
    <div className="notice-heading inbox-meta">
        {data && <p className="team-meta" role="status">읽지 않은 알림 {data.unreadCount}건</p>}
      <a className="team-text-link" href={notificationsPath}>알림 설정</a>
    </div>
    {!data && query.checking && <p role="status">알림을 확인하고 있어요.</p>}
    <RequestError error={error ?? action.error} />
    {!!data?.items.length && views.navigation('알림 보기', ['전체', '안 읽음', '읽음'])}
    {data && data.items.length > 0 && !data.items.some(item => views.current === '전체' || views.current === (item.readAt ? '읽음' : '안 읽음')) &&
      <p className="mobile-review" role="status">불러온 알림 중 해당하는 항목이 없어요.</p>}
    {data && (data.items.length ? <ul className="meeting-preparations catalog-items">
      {data.items.map(item => <li key={item.id} {...views.panel('전체', item.readAt ? '읽음' : '안 읽음')} className={'notice-row' + (item.readAt ? '' : ' notice-unread')}>
        <p className="team-meta" id={'notice-team-' + item.id}>
          {query.checking ? '팀 확인 중' : data.labels.get(item.teamId) ?? '팀 이름 확인 불가'}
        </p>
        <div className="notice-heading"><strong>{item.title}</strong>
          <span className="team-meta">{item.readAt ? '읽음' : '읽지 않음'}</span></div>
        <p className="meeting-summary">{item.body}</p>
        <p className="team-meta">발행 <SeoulDate value={item.createdAt} /></p>
        <button type="button" className="team-text-button" disabled={busy} aria-describedby={'notice-team-' + item.id}
          onClick={() => void action.run(signal => open(item, signal))}>
          {item.publicationId ? '회의록 열기' : item.meetingId ? '회차 열기' : '팀 열기'}
        </button>
      </li>)}
    </ul> : <p className="notice-empty"><MobileIcon name="inbox" />받은 공지와 일정 알림이 없어요.</p>)}
    <div className="team-actions">
      {data?.nextCursor && <button type="button" className="team-secondary" disabled={busy}
        onClick={() => void action.run(async signal => {
          const cursor = data.nextCursor;
          const older = await readPage(cursor, signal).catch(error => {
            if (!signal.aborted && error instanceof TeamApiError && [403, 404].includes(error.status)) query.reload();
            throw error;
          });
          if (!signal.aborted) query.update(previous => previous === data && previous.nextCursor === cursor
            ? { ...older, items: [...previous.items, ...older.items] } : previous);
        })}>지난 알림 더 보기</button>}
      <button type="button" className="team-text-button" disabled={busy} onClick={query.reload}>알림함 새로고침</button>
    </div>
  </section>;
}
