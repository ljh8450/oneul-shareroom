import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { readTeamJson, TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { teamPath } from '../../teamEntry';
import type { BoardProps } from './CommunityEntry';
import type { Board, Draft, Screen } from './community';
import { kinds, slots, topics } from './community';
import { Card, Segments, Select } from './CommunityCard';
import { Activity, Detail, Publish } from './CommunityForms';
import type { Save } from './CommunityForms';
import './community.css';

const titles = { feed: '모집 찾기', mine: '내 활동', write: '모집글 쓰기', apply: '참여 신청', review: '신청 검토',
  join: '참여 확인', close: '모집 마감', unblock: '차단 해제', safety: '글 관리' };
const base = '/api/community';

export function CommunityBoard({accountId, from, teamId, checkSession, refresh, hasDraft, close}:
  BoardProps & {close: () => void}) {
  const [screen, setScreen] = useState<Screen>({ view: teamId ? 'write' : 'feed' });
  const [filter, setFilter] = useState({kind: from === 'friends' ? '' : 'TEAM', topic: '', slot: '', page: 0});
  const [notice, setNotice] = useState<{message: string; destination?: string}>();
  const [active, setActive] = useState(!document.hidden);
  const [retry, setRetry] = useState(false);
  const content = useRef<HTMLDivElement>(null);
  const title = useRef<HTMLHeadingElement>(null);
  const request = useRef<{body: string; key: string} | null>(null);
  const action = useTeamAction(checkSession);
  const {view} = screen;
  const secondary = !['feed','mine','write'].includes(view);
  const read = useCallback(async (signal: AbortSignal) => {
    const params = new URLSearchParams();
    for (const [key, value] of Object.entries(filter)) if (value) params.set(key, String(value));
    return readTeamJson<Board>(base + (params.size ? '?' + params : ''), signal, accountId);
  }, [accountId, filter]);
  const query = useTeamQuery(read, active, checkSession);
  const board = active && !query.checking && query.result.kind === 'ready' ? query.result.data : undefined;
  const error = action.error ?? (query.result.kind === 'error' ? query.result.error : null);
  const back = () => go({view: view === 'apply' || view === 'safety' ? 'feed' : 'mine'});

  useEffect(() => {
    const update = () => {
      setActive(!document.hidden);
      if (document.hidden) setNotice(undefined);
    };
    document.addEventListener('visibilitychange', update);
    return () => document.removeEventListener('visibilitychange', update);
  }, []);
  useLayoutEffect(() => {
    content.current?.scrollTo(0,0);
    title.current?.focus({preventScroll:true});
  }, [view,filter.page]);
  function go(next: Screen) {
    setScreen(next);
    setNotice(undefined);
    setRetry(false);
    action.setError(null);
  }
  function reload() {
    setRetry(false);
    setNotice(undefined);
    action.setError(null);
    query.reload();
  }
  const save: Save = (path, body, message, next = 'mine', kind) => {
    const payload = JSON.stringify(body);
    if (request.current?.body !== path + payload)
      request.current = {body: path + payload, key: crypto.randomUUID()};
    const key = request.current.key;
    void action.run(async signal => {
      setNotice(undefined);
      try {
        const result = await write(base + path, accountId, signal,
          {method: 'POST', body: payload, headers: {'Idempotency-Key': key}});
        const { destination } = await result.json() as { destination: string | null };
        if (signal.aborted) return;
        request.current = null;
        if (kind) refresh?.();
        setScreen({view: next});
        setNotice({message, destination: destination && kind
          ? kind === 'TEAM' ? teamPath(destination) : '/friends#chat-' + destination : undefined});
        setRetry(false);
        query.reload();
        content.current?.scrollTo(0,0);
      } catch (error) {
        if (!signal.aborted) {
          setRetry(true);
          content.current?.scrollTo(0,0);
        }
        throw error;
      }
    });
  };
  const count = board && board.received.filter(a => a.status === 'PENDING').length
    + board.sent.filter(a => a.status === 'APPROVED').length;
  return <div className="cb" aria-busy={action.busy}>
    <div className="cb-top">
      {secondary && <button className="cb-icon" type="button" onClick={back} disabled={action.busy} aria-label="뒤로">
        <span aria-hidden="true">‹</span></button>}
      <h2 ref={title} tabIndex={-1}>{secondary ? titles[view] : '커뮤니티'}</h2>
      {!secondary && <button className="cb-icon" type="button" aria-label="게시판 새로고침" onClick={reload}
        disabled={action.busy || query.checking}><MobileIcon name="refresh" /></button>}
      <button className="cb-icon" type="button" aria-label="게시판 닫기" disabled={action.busy} onClick={close}>×</button>
    </div>
    {!secondary && <nav className="cb-tabs" aria-label="모집 게시판">
      {(['feed','mine','write'] as const).map(key => <button type="button" key={key} aria-pressed={key === view}
        disabled={action.busy} onClick={() => go({view:key})}>
        {titles[key]}{key === 'mine' && !!count && <b>{count}</b>}</button>)}
    </nav>}
    <div className="cb-content" ref={content}>
      {view === 'feed' && <div className="cb-filter">
        <Segments label="모집 구분" values={{'':'전체', ...kinds}} value={filter.kind}
          change={kind => setFilter({...filter, kind, page:0})}/>
        <Select label="주제" all="모든 주제" values={topics} value={filter.topic}
          change={topic => setFilter({...filter, topic, page:0})}/>
        <Select label="시간대" all="모든 시간" values={slots} value={filter.slot}
          change={slot => setFilter({...filter, slot, page:0})}/>
      </div>}
      {active && notice && <div className="cb-hint" role="status">{notice.message}
        {notice.destination && <a href={notice.destination} onClick={event => {
          if (hasDraft && !window.confirm('이동하면 보내지 않은 메시지나 첨부가 사라져요. 이동할까요?')) {
            event.preventDefault(); return;
          }
          close();
        }}>{notice.destination.startsWith('/teams/') ? '팀 열기' : '친구 채팅 열기'} ›</a>}</div>}
      {error != null ? <div className="cb-alert" role="alert">
        <p>{error instanceof TeamApiError && [403,404,409].includes(error.status)
          ? '모집 상태나 권한이 바뀌었거나 신청 한도에 도달했어요. 최신 목록을 확인해 주세요.'
          : retry ? '저장 결과를 확인할 수 없어요. 내 활동에서 다시 확인해 주세요.' : teamErrorMessage(error)}</p>
        <button type="button" onClick={() => { if (retry) go({view:'mine'}); reload(); }}>
          {retry ? '내 활동 확인' : '다시 시도'}</button>
      </div> : !board ? <p role="status">모집글을 불러오고 있어요.</p> : <>
        {view === 'feed' && <>
          <div className="cb-line cb-intro"><h3>모집 중</h3><small>최근 글부터 · 이름 비공개</small></div>
          {!board.posts.length ? <div className="cb-empty">
            <h3>{filter.topic || filter.kind || filter.slot || filter.page ? '조건에 맞는 모집글이 없어요' : '지금은 새 모집글이 없어요'}</h3>
            <p>내가 신청한 글은 내 활동에서 볼 수 있어요.</p>
            <div className="cb-actions">
              {!!(filter.topic || filter.kind || filter.slot || filter.page) && <button type="button"
                onClick={() => setFilter({kind:'', topic:'', slot:'', page:0})}>전체 보기</button>}
              <button type="button" className="cb-primary" onClick={() => go({view:'write'})}>첫 모집글 올리기</button>
            </div>
          </div> : <div className="cb-grid">
            {board.posts.map(post => <Card post={post} key={post.id}>
              <div className="cb-actions">
                <button type="button" className="cb-accent" onClick={() => go({view:'apply',id:post.id})}>신청하기</button>
                <button type="button" className="cb-more" aria-label="숨김·차단·신고"
                  onClick={() => go({view:'safety', id:post.id})}>•••</button>
              </div>
            </Card>)}
          </div>}
          {(filter.page > 0 || board.more) && <div className="cb-pages">
            <button type="button" disabled={!filter.page} onClick={() => setFilter({...filter, page:filter.page - 1})}>이전</button>
            <b>{filter.page + 1}</b>
            <button type="button" disabled={!board.more} onClick={() => setFilter({...filter, page:filter.page + 1})}>다음</button>
          </div>}
        </>}
        <fieldset className="cb-form" disabled={action.busy}>
          {view === 'mine' && <Activity {...{board,go}}/>}
          {view === 'write' && <Publish {...{board,teamId,go,save}} initialKind={(from === 'friends' ? 'FRIEND' : 'TEAM') as Draft['kind']}/>}
          {'id' in screen && <Detail {...{screen,board,back,save}}/>}
        </fieldset>
      </>}
    </div>
  </div>;
}
