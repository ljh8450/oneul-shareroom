import { dayLabel, inboxDays, InboxRow } from './InboxFeed';
import { openInteraction, useInteractions } from './Interactions';
import { refreshInbox, useChangeRefresh } from './InboxBadge';
import { ChoiceBar } from '../../shared/ui/ChoiceBar';
import { MobileIcon } from '../../MobileIcon';
import { teamLabels } from '../team/teamLabels';
import { useCallback, useState } from 'react';
import { toInputTime } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { getInbox, markNoticeRead } from './noticeApi';
import type { InboxNotice } from './noticeApi';
import { meetingPath, navigateTo, notificationsPath, supportPath, teamPath } from '../../teamEntry';
import { TeamApiError } from '../../shared/api/http';
import { usePageQuery, useTeamAction } from '../../shared/api/useTeamRequests';
import './inbox.css';

async function readPage(cursor: string | null, signal: AbortSignal) {
  const page = await getInbox(cursor, signal);
  const labels = page.items.length || cursor ? await teamLabels(signal) : new Map<string, string>();
  return { ...page, labels };
}

export function NoticeInbox({ accountId, active, checkSession }: {
  accountId: string; active: boolean; checkSession: () => void;
}) {
  const read = useCallback((signal: AbortSignal) => readPage(null, signal), []);
  const [deliveries, refresh] = useState(0);
  const interactions = useInteractions(accountId, active, checkSession, deliveries);
  const query = usePageQuery(read, active, checkSession, true, deliveries);
  useChangeRefresh('inbox-changed', active, query.checking || interactions.checking, refresh);
  const action = useTeamAction(checkSession);
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error
    : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const [filter, setFilter] = useState('전체');
  const days = inboxDays(data?.items ?? [], interactions.items, filter);
  const busy = !active || action.busy;
  const loading = (!data && query.checking) || interactions.loading;
  const unread = data && !interactions.error && !loading ? data.unreadCount + interactions.unread : null;
  const today = toInputTime(new Date().toISOString()).slice(0, 10);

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

  function reload() {
    action.setError(null);
    refreshInbox(true);
  }

  return <section className="team-card catalog-panel inbox-panel" aria-labelledby="inbox-heading">
    <div className="inbox-title">
      <div>
        <h1 id="inbox-heading">알림함</h1>
        {unread != null && <p role="status">읽지 않은 알림 {unread}건</p>}
      </div>
      <div className="inbox-actions">
        <button aria-label="알림함 새로고침" title="알림함 새로고침" type="button"
          disabled={busy || query.checking || interactions.checking} onClick={reload}>
          <MobileIcon name="refresh"/>
        </button>
        <a href={notificationsPath} aria-label="알림 설정" title="알림 설정">
          <MobileIcon name="settings"/><span>알림 설정</span>
        </a>
        <a href={supportPath} aria-label="고객센터 문의하기" title="고객센터 문의하기">
          <MobileIcon name="support"/><span>문의하기</span>
        </a>
      </div>
    </div>
    <ChoiceBar label="알림 보기" value={filter} onChoose={setFilter}
      options={['전체', '안 읽음', '읽음'].map(label => ({ id: label, label }))} />
    {loading && <p role="status">알림을 확인하고 있어요.</p>}
    {interactions.error != null && <div className="inbox-error">
      <p>친구·응원·채팅 알림을 불러오지 못했어요.</p>
      <RequestError error={interactions.error}/>
      <button className="team-text-button" onClick={interactions.reload}>다시 확인</button>
    </div>}
    {error != null && <div className="inbox-error">
      <p>팀 공지와 일정을 불러오지 못했어요.</p>
      <RequestError error={error}/>
      <button className="team-text-button" onClick={query.reload}>다시 확인</button>
    </div>}
    {action.error instanceof TeamApiError && action.error.status === 404
      ? <p role="status">알림이 바뀌었거나 만료됐어요. 최신 목록을 확인해 주세요.</p>
      : <RequestError error={action.error}/>}
    {!loading && !days.size && data && !interactions.error && <div className="inbox-empty" role="status">
      <MobileIcon name={filter === '안 읽음' ? 'checkList' : 'inbox'}/>
      <strong>{filter === '전체' ? '아직 받은 알림이 없어요' : filter === '안 읽음' && !unread
        ? '모든 알림을 읽었어요' : '불러온 알림 중 ' + (filter === '안 읽음' ? '읽지 않은' : '읽은') + ' 알림이 없어요'}</strong>
      {filter === '전체' ? <p>친구 소식과 모임 공지를 여기서 확인할 수 있어요.</p>
        : <button className="team-text-button" onClick={() => setFilter('전체')}>전체 알림 보기</button>}
    </div>}
    {[...days].map(([day, entries]) => <section key={day} className="inbox-day" aria-labelledby={'day-' + day}>
      <h2 id={'day-' + day}>{dayLabel(day, today)}</h2>
      <ul>
        {entries.map(entry => 'interaction' in entry
          ? <InboxRow key={entry.key} entry={entry} disabled={busy || interactions.checking}
              onOpen={() => void action.run(async signal => {
                try {
                  await openInteraction(entry.interaction, accountId, signal);
                } catch (e) {
                  if (!signal.aborted) interactions.reload();
                  throw e;
                }
              })}/>
          : <InboxRow key={entry.key} entry={entry} disabled={busy || query.checking}
              teamName={query.checking ? '팀 확인 중' : data?.labels.get(entry.notice.teamId) ?? '팀 이름 확인 불가'}
              onOpen={() => void action.run(signal => open(entry.notice, signal))}/>)}
      </ul>
    </section>)}
    {data?.nextCursor && <div className="inbox-older">
      <button type="button" className="team-secondary" disabled={busy || query.checking}
        onClick={() => void action.run(async signal => {
          const cursor = data.nextCursor;
          const older = await readPage(cursor, signal).catch(error => {
            if (!signal.aborted && error instanceof TeamApiError && [403, 404].includes(error.status)) query.reload();
            throw error;
          });
          if (!signal.aborted) query.update(previous => previous === data && previous.nextCursor === cursor
            ? { ...older, items: [...previous.items, ...older.items] } : previous);
        })}>지난 알림 더 보기</button>
    </div>}
  </section>;
}
