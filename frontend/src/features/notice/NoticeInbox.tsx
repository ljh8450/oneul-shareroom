import { allTypes, dayLabel, inboxPage, InboxRow, inboxTypes, noticeTypes, pageSize } from './InboxFeed';
import { openInteraction, useInteractions } from './Interactions';
import { refreshInbox, useChangeRefresh } from './InboxBadge';
import { ChoiceBar } from '../../shared/ui/ChoiceBar';
import { MobileIcon } from '../../MobileIcon';
import { teamLabels } from '../team/teamLabels';
import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { toInputTime } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { getInbox, markNoticeRead } from './noticeApi';
import type { InboxNotice } from './noticeApi';
import { friendsPath, meetingPath, navigateTo, notificationsPath, supportPath, teamPath } from '../../teamEntry';
import { TeamApiError } from '../../shared/api/http';
import { usePageQuery, useTeamAction } from '../../shared/api/useTeamRequests';
import './inbox.css';
import { useRemember } from '../../recentSummary';

// Only an opaque marker goes in history. Keep no notice content, item ids or cursors for Back.
const initialView = { filter: '전체', type: allTypes, page: 0 };
let previous: { accountId: string; view: typeof initialView; offset: number; marker: number } | null = null;
let marker = 0;

export function NoticeInbox({ accountId, active, checkSession }: {
  accountId: string; active: boolean; checkSession: () => void;
}) {
  const read = useCallback((signal: AbortSignal) => getInbox(null, signal), []);
  const [deliveries, refresh] = useState(0);
  const interactions = useInteractions(accountId, active, checkSession, deliveries);
  const query = usePageQuery(read, active, checkSession, true, deliveries);
  useChangeRefresh('inbox-changed', active, query.checking || interactions.checking, refresh);
  const action = useTeamAction(checkSession);
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  // A slow team directory shouldn't block the notice contents. Never display
  // labels from a previous result, even on a same-account refresh.
  const [directory, setDirectory] = useState<{source: NonNullable<typeof data>; names: Map<string, string>}>();
  useEffect(() => {
    if (!data?.items.length || !active) {
      setDirectory(undefined);
      return;
    }
    const controller = new AbortController();
    void teamLabels(controller.signal).then(names => {
      if (!controller.signal.aborted) setDirectory({ source: data, names });
    }).catch(() => { if (!controller.signal.aborted) checkSession(); });
    return () => controller.abort();
  }, [data, active, checkSession]);
  const error = query.result.kind === 'error' ? query.result.error
    : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const panel = useRef<HTMLElement>(null);
  const jump = useRef<HTMLSelectElement>(null);
  const focusPage = useRef(false);
  const [back] = useState(() => previous?.accountId === accountId && previous.marker === history.state?.inbox
    ? previous : null);
  const [view, setView] = useState(back?.view ?? initialView);
  const { filter, type } = view;
  const { days, page, pages, total } = inboxPage(data?.items ?? [], interactions.items, filter, type, view.page);
  const filtered = filter !== '전체' || type !== allTypes;
  const busy = !active || action.busy;
  const loading = (!data && query.checking) || interactions.loading;
  const unread = data && !interactions.error && !loading ? data.unreadCount + interactions.unread : null;
  useRemember('inbox', data, action.busy || action.error || error || interactions.error ? null
    : active && !query.checking && !interactions.checking ? unread : undefined);
  const today = toInputTime(new Date().toISOString()).slice(0, 10);

  useLayoutEffect(() => {
    if (focusPage.current) jump.current?.focus({ preventScroll: true });
    focusPage.current = false;
  }, [page]);

  useLayoutEffect(() => {
    if (action.error) panel.current?.scrollIntoView({ block: 'start' });
  }, [action.error]);

  useLayoutEffect(() => {
    if (!back || previous !== back || !active || query.checking || interactions.checking) return;
    previous = null;
    if (!data || interactions.error || page !== back.view.page || !total) {
      setView(initialView);
      window.scrollTo(0, 0);
      return;
    }
    const rows = panel.current!.querySelectorAll<HTMLElement>('.notice-row');
    const row = rows[Math.min(back.offset, rows.length - 1)];
    row.querySelector<HTMLButtonElement>('.inbox-open')?.focus({ preventScroll: true });
    row.scrollIntoView({ block: 'nearest' });
  }, [back, active, query.checking, interactions.checking, data, interactions.error, page, total]);

  function remember(key: string) {
    const offset = [...days.values()].flat().findIndex(entry => entry.key === key);
    try {
      history.replaceState({ ...history.state, inbox: ++marker }, '');
      previous = { accountId, view: { ...view, page }, offset, marker };
    } catch {
      previous = null;
    }
  }

  function show(next: typeof initialView) {
    setView(next);
    panel.current?.scrollIntoView({ block: 'start' });
  }

  function goToPage(page: number) {
    focusPage.current = true;
    show({ filter, type, page });
  }

  async function open(item: InboxNotice, key: string, signal: AbortSignal) {
    try {
      const latest = await markNoticeRead(item.id, accountId, signal);
      if (signal.aborted) return;
      const path = latest.meetingId ? meetingPath(latest.teamId, latest.meetingId) : teamPath(latest.teamId);
      remember(key);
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

  return <section ref={panel} className="team-card catalog-panel inbox-panel" aria-labelledby="inbox-heading">
    <div className="inbox-tools">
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
      <div className="inbox-filters">
        <ChoiceBar label="알림 보기" value={filter} onChoose={filter => show({ filter, type, page: 0 })}
          options={['전체', '안 읽음', '읽음'].map(label => ({ id: label, label }))} />
        <select aria-label="알림 종류" value={type} onChange={e => show({ filter, type: e.target.value, page: 0 })}>
          {inboxTypes.map(name => <option key={name}>{name}</option>)}
        </select>
      </div>
    </div>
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
    {filtered && !loading && days.size > 0 && <div className="inbox-result">
      <span role="status">불러온 알림 중 {total}건</span>
      <button type="button" className="team-text-button" onClick={() => {
        show(initialView);
        panel.current?.querySelector<HTMLButtonElement>('.choice-bar button')?.focus({ preventScroll: true });
      }}>필터 지우기</button>
    </div>}
    {!loading && !days.size && data && !interactions.error && <div className="inbox-empty" role="status">
      <MobileIcon name={filter === '안 읽음' ? 'checkList' : 'inbox'}/>
      <strong>{!filtered ? '아직 받은 알림이 없어요' : type !== allTypes ? '불러온 알림 중 조건에 맞는 알림이 없어요' : filter === '안 읽음' && !unread
        ? '모든 알림을 읽었어요' : '불러온 알림 중 ' + (filter === '안 읽음' ? '읽지 않은' : '읽은') + ' 알림이 없어요'}</strong>
      {!filtered ? <>
        <p>친구 소식과 모임 공지를 여기서 확인할 수 있어요.</p>
        <div className="inbox-start">
          <a className="team-secondary" href={friendsPath}>친구 보기</a>
          <a className="team-secondary" href="/teams">팀 보기</a>
        </div>
      </> : <button className="team-text-button" onClick={() => show(initialView)}>전체 알림 보기</button>}
    </div>}
    {[...days].map(([day, entries], index) => <section key={day} className="inbox-day" aria-labelledby={'day-' + day}>
      <div className="inbox-day-heading">
        <h2 id={'day-' + day}>{dayLabel(day, today)}</h2>
        {index === 0 && pages > 1 && <select ref={jump} aria-label="알림 페이지" value={page}
          onChange={e => goToPage(Number(e.target.value))}>
          {Array.from({length: pages}, (_, i) => <option key={i} value={i}>
            {i * pageSize + 1}–{Math.min((i + 1) * pageSize, total)} / {total}건
          </option>)}
        </select>}
      </div>
      <ul>
        {entries.map(entry => 'interaction' in entry
          ? <InboxRow key={entry.key} entry={entry} disabled={busy || interactions.checking}
              onOpen={() => void action.run(async signal => {
                try {
                  if (entry.interaction.kind !== 'FRIEND' || !entry.interaction.cheer) remember(entry.key);
                  await openInteraction(entry.interaction, accountId, signal);
                } catch (e) {
                  previous = null;
                  if (!signal.aborted) interactions.reload();
                  throw e;
                }
              })}/>
          : <InboxRow key={entry.key} entry={entry} disabled={busy || query.checking}
              teamName={query.checking || directory?.source !== data ? '팀 확인 중' : directory.names.get(entry.notice.teamId) ?? '팀 이름 확인 불가'}
              onOpen={() => void action.run(signal => open(entry.notice, entry.key, signal))}/>)}
      </ul>
    </section>)}
    {pages > 1 && <nav className="inbox-pages" aria-label="알림 페이지 이동">
      <button type="button" className="team-secondary" disabled={!page}
        onClick={() => goToPage(page - 1)}>이전</button>
      <span aria-live="polite">{page + 1} / {pages}</span>
      <button type="button" className="team-secondary" disabled={page + 1 === pages}
        onClick={() => goToPage(page + 1)}>다음</button>
    </nav>}
    {data?.nextCursor && page + 1 === pages && (type === allTypes || noticeTypes.includes(type)) && <div className="inbox-older">
      <button type="button" className="team-secondary" disabled={busy || query.checking}
        onClick={() => void action.run(async signal => {
          const cursor = data.nextCursor;
          const older = await getInbox(cursor, signal).catch(error => {
            if (!signal.aborted && error instanceof TeamApiError && [403, 404].includes(error.status)) query.reload();
            throw error;
          });
          if (signal.aborted) return;
          query.update(previous => previous === data && previous.nextCursor === cursor
            ? { ...older, items: [...previous.items, ...older.items] } : previous);
          if (total > 0 && total % pageSize === 0) {
            setView(current => current === view ? { ...view, page: page + 1 } : current);
          }
        })}>지난 알림 더 보기</button>
    </div>}
  </section>;
}
