import { useRemember } from '../../recentSummary';
import { InviteCode } from '../../shared/ui/InviteCode';
import { clearFriendInvite, friendFragment, friendInvite, navigateTo, studyPath } from '../../teamEntry';
import { useCallback, useEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { withTimeout } from '../../shared/api/session';
import { useQuietPoll } from '../../shared/api/useQuietPoll';
import { usePageQuery, useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { PageHeading } from '../../shared/ui/PageHeading';
import { RequestError } from '../../shared/ui/RequestError';
import { refreshInbox, useChangeRefresh } from '../notice/InboxBadge';
import { ChatDock, readForViewer, Room } from './Chat';
import { FriendCheer } from './FriendCheer';
import { CheerIcon } from '../../shared/ui/CheerChoices';
import type { Friend, FriendList } from './friendEntry';
import type { useRecentFriends } from './useRecentFriends';
import { CommunityEntry } from '../community/CommunityEntry';
import './friends.css';

type Props = { accountId: string; checkSession: () => void };
const phone = matchMedia('(max-width:767px)');
const contactPage = 12;
const requestPage = 5;

function unread(friend: Friend) {
  const count = friend.unreadMessages ?? 0;
  return Number.isSafeInteger(count) && count > 0 ? count : 0;
}

export function FriendsLoading() {
  return <div className="friends-loading" role="status" aria-label="친구를 불러오는 중이에요.">
    <div className="team-page-heading chat-heading" aria-hidden="true"><h1>친구</h1></div>
    <div className="friends-grid" aria-hidden="true">
      <div className="friend-list">
        <header><h2>내 친구</h2><span className="spinner" /></header>
        <div className="friend-skeleton" /><div className="friend-skeleton" />
      </div>
      {!phone.matches && <div className="friend-conversation" />}
    </div>
  </div>;
}

function AddFriend({ accountId, checkSession, close, sent, token }: Props & {
  close: () => void; sent: () => void; token: string | null;
}) {
  const box = useRef<HTMLDialogElement>(null);
  const [link, setLink] = useState('');
  const [hint, setHint] = useState('');
  const action = useTeamAction(checkSession);
  const preview = useCallback(async (signal: AbortSignal) => {
    const response = await write('/api/friends/invitations/preview', accountId, signal,
      {method: 'POST', body: JSON.stringify({token})});
    return await response.json() as {displayName: string; self: boolean};
  }, [accountId, token]);
  const query = useTeamQuery(preview, !!token, checkSession, false);
  const peer = query.result.kind === 'ready' ? query.result.data : null;
  useEffect(() => {
    const dialog = box.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);
  const error = action.error ?? (token && query.result.kind === 'error' ? query.result.error : null);
  return <dialog className="team-dialog friend-add" ref={box} aria-label="친구 추가"
    onCancel={e => { e.preventDefault(); if (!action.busy) close(); }}>
    <h2>{token ? '친구 초대' : '친구 추가'}</h2>
    {token ? <>
      {peer ? peer.self ? <p>내가 만든 초대예요. 친구에게 링크를 보내 주세요.</p> : <>
        <p><strong>{peer.displayName}</strong> 님에게 친구 요청을 보낼까요? 상대가 수락하면 둘만의 대화를 시작할 수 있어요.</p>
        <button type="button" className="team-primary" disabled={action.busy || query.checking} onClick={() => {
          void action.run(async signal => {
            await write('/api/friends', accountId, signal, {method:'POST', body:JSON.stringify({token})});
            if (!signal.aborted) sent();
          });
        }}>요청 보내기</button>
      </> : !error && <p role="status">초대 확인 중…</p>}
    </> : <>
      <p>링크를 보내거나 QR 코드를 보여 주세요. 친구가 요청을 보내면 내가 수락해요.</p>
      {!link ? <>
        <p className="team-meta">한 명만 24시간 안에 쓸 수 있어요. 새로 만들면 이전 링크는 만료돼요.</p>
        <button className="team-primary" type="button" disabled={action.busy} onClick={() => void action.run(async signal => {
          const response = await write('/api/friends/invitations', accountId, signal, {method:'POST'});
          const invite = await response.json();
          if (!signal.aborted) setLink(location.origin + '/friends#invite=' + invite.token);
        })}>초대 링크와 QR 만들기</button>
      </> : <>
        <InviteCode value={link} size={192} marginSize={4} title="친구 초대 QR 코드"/>
        <p className="team-meta">발급 후 24시간 · 한 명만 사용 가능</p>
        <div className="friend-actions">
          <button className="team-primary" type="button" onClick={async () => {
            try { await navigator.clipboard.writeText(link); setHint('초대 링크를 복사했어요.'); }
            catch { setHint('복사 권한을 확인하거나 QR 코드를 보여 주세요.'); }
          }}>링크 복사</button>
          {navigator.share && <button className="team-secondary" type="button" onClick={async () => {
            try { await navigator.share({title:'오늘, 공유함 친구 초대', url: link}); }
            catch (e) { if (!(e instanceof DOMException && e.name === 'AbortError')) setHint('링크 복사를 이용해 주세요.'); }
          }}>공유하기</button>}
        </div>
        <p role="status">{hint}</p>
      </>}
    </>}
    {error != null && <p role="alert" className="team-error">{error instanceof TeamApiError && error.status === 409
      ? '이미 친구이거나 요청이 진행 중이에요. 목록을 확인하세요.'
      : error instanceof TeamApiError && error.status === 404 ? '만료되었거나 이미 쓴 초대예요. 새 링크를 요청하세요.'
      : teamErrorMessage(error)}</p>}
    {token && query.result.kind === 'error' && <button className="team-secondary" onClick={query.reload}>다시 확인</button>}
    <button type="button" className="team-text-button" disabled={action.busy} onClick={close}>닫기</button>
  </dialog>;
}

export function FriendsPage({ accountId, checkSession, verified, friends, takeFriends }: Props & {
  verified: boolean; friends: ReturnType<typeof useRecentFriends>; takeFriends: (id: string) => FriendList | undefined;
}) {
  const [mobile, setMobile] = useState(phone.matches);
  const token = friendInvite();
  const [adding, add] = useState(!!token);
  useEffect(() => {
    if (token) add(true);
  }, [token]);
  const [note, setNote] = useState('');
  const [confirm, setConfirm] = useState(false);
  function closeInvite() { clearFriendInvite(); add(false); }
  const link = friendFragment.exec(location.hash.toLowerCase());
  const chat = link?.[1] === 'chat' ? link[2] : '';
  const [selected, select] = useState(chat);
  const previousChat = useRef(chat);
  const [accepted, setAccepted] = useState('');
  const [hasDraft, setHasDraft] = useState(false);
  const [communityOpen, setCommunityOpen] = useState(false);
  const requested = link?.[1] === 'request' ? link[2] : '';
  const [search, setSearch] = useState('');
  const [unreadOnly, setUnreadOnly] = useState(false);
  const [requestsOpen, setRequestsOpen] = useState<boolean>();
  const [contactLimit, setContactLimit] = useState(contactPage);
  const [requestLimit, setRequestLimit] = useState(requestPage);
  const listRef = useRef<HTMLElement>(null);
  const searchRef = useRef<HTMLInputElement>(null);
  const linkedRequest = useRef<HTMLDivElement>(null);
  const opened = useRef('');
  const [removing, remove] = useState('');
  const [cheering, cheer] = useState('');
  const [sentTo, setSentTo] = useState('');
  const [notice, notify] = useState('');
  const [tick, refresh] = useState(0);
  const read = useCallback((signal: AbortSignal) => {
    const initial = takeFriends(accountId);
    return initial ? Promise.resolve(initial) : withTimeout(signal, 20_000, child =>
      readForViewer<FriendList>('/api/friends', accountId, child));
  }, [accountId, takeFriends]);
  const query = usePageQuery(read, verified, checkSession, true, tick);
  const action = useTeamAction(checkSession);
  const { recent, remember } = friends;
  const loaded = query.result.kind === 'ready' ? query.result.data.items : undefined;
  const preview = verified && !token && !link && query.result.kind === 'loading'
    && recent && recent.expires > Date.now() ? recent.contacts : undefined;
  const people = loaded ?? [];
  const contacts = people.filter(p => p.status === 'FRIEND');
  const totalUnread = contacts.reduce((total, person) => total + unread(person), 0);
  const requests = people.filter(p => p.status !== 'FRIEND');
  useRemember('friends', loaded, action.busy || action.error || query.result.kind === 'error' ||
    (query.result.kind === 'ready' && query.result.refreshFailure) ? null
    : verified && loaded ? contacts.length : undefined, requests.filter(p => p.status === 'RECEIVED').length);
  // A tap on a preview only records intent. Only live contacts can mount a room or dialog.
  const displayed = preview?.map<Friend>(p => ({ ...p, status: 'FRIEND', note: null })) ?? contacts;
  // Filter the verified snapshot locally. The short-lived preview contains names only.
  const term = loaded ? search.trim().toLowerCase() : '';
  const filtering = !!loaded && (unreadOnly || !!term);
  const matches = filtering ? displayed.filter(p => (!unreadOnly || unread(p) > 0) &&
    (p.displayName.toLowerCase().includes(term) || p.note?.toLowerCase().includes(term))) : displayed;
  // Keep a new friend or the linked conversation reachable without paging through the directory.
  const first = matches.find(p => p.id === (accepted || chat));
  const visible = first ? [first, ...matches.filter(p => p !== first)] : matches;
  const pending = unreadOnly ? [] : requests.filter(p => p.displayName.toLowerCase().includes(term));
  const received = pending.filter(p => p.status === 'RECEIVED').length;
  // Keep a linked request in the first group even when it arrived much earlier.
  const linked = pending.find(p => p.id === requested && p.status === 'RECEIVED');
  const ordered = linked ? [linked, ...pending.filter(p => p !== linked)] : pending;
  const expanded = requestsOpen ?? (!!linked || !contacts.length || !!term);
  function applyFilter(value: string, onlyUnread: boolean) {
    setSearch(value);
    setUnreadOnly(onlyUnread);
    setContactLimit(contactPage);
    setRequestLimit(requestPage);
    setRequestsOpen(undefined);
  }
  function showMore(kind: 'requests' | 'contacts') {
    const index = kind === 'requests' ? requestLimit : contactLimit;
    if (kind === 'requests') setRequestLimit(index + requestPage);
    else setContactLimit(index + contactPage);
    requestAnimationFrame(() => listRef.current?.querySelectorAll<HTMLElement>(
      kind === 'requests' ? '.friend-requests [role=group]' : '.friend-contact')[index]?.focus());
  }
  const active = contacts.find(p => p.id === selected);
  // Never open or mark a room as read until an explicit choice from the verified list.
  const unreadChats = !mobile && verified && !active && query.result.kind === 'ready' && !query.result.refreshFailure
    ? matches.filter(person => unread(person) > 0).slice(0, 3) : [];
  function chooseChat(id: string) {
    select(id);
    cheer('');
    notify('');
    remove('');
  }
  const recipient = contacts.find(p => p.id === cheering);
  useEffect(() => {
    if (!sentTo) return;
    const timer = window.setTimeout(() => setSentTo(''), 3000);
    return () => clearTimeout(timer);
  }, [sentTo]);
  const failure = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  useEffect(() => {
    // A refresh or mutation must not renew an old list's lifetime.
    if (loaded) remember(loaded);
  }, [loaded, remember]);
  useEffect(() => {
    if (action.busy || failure) remember();
  }, [action.busy, failure, remember]);
  useEffect(() => {
    if (!verified) return;
    const resize = () => setMobile(phone.matches);
    phone.addEventListener('change', resize);
    return () => phone.removeEventListener('change', resize);
  }, [verified]);
  useQuietPoll('friends', verified && !action.busy, query, refresh, adding || requests.length > 0);
  useChangeRefresh('friends-changed', verified, query.checking || action.busy, refresh);
  useEffect(() => {
    // Moving between two notification links can change only the hash, without a remount.
    if (previousChat.current === chat) return;
    previousChat.current = chat;
    if (!chat || chat === selected) return;
    if (hasDraft && !window.confirm('보내지 않은 메시지나 첨부가 사라져요. 다른 대화로 이동할까요?')) return;
    applyFilter('', false);
    setAccepted('');
    select(chat);
    notify('');
  }, [chat, selected, hasDraft]);
  useEffect(() => {
    if (query.result.kind === 'error') { select(''); cheer(''); }
  }, [query.result.kind]);
  useEffect(() => {
    if (selected && !active && query.result.kind === 'ready') { select(''); notify('친구 목록이 변경됐어요.'); }
  }, [selected, active, query.result.kind]);
  useEffect(() => {
    if (cheering && !recipient && query.result.kind === 'ready') { cheer(''); notify('친구 목록이 변경됐어요.'); }
  }, [cheering, recipient, query.result.kind]);
  useEffect(() => {
    if (!requested) { opened.current = ''; return; }
    if (opened.current === requested || query.result.kind !== 'ready' || query.checking || failure) return;
    if (filtering || !expanded) {
      applyFilter('', false);
      setRequestsOpen(true);
      return;
    }
    opened.current = requested;
    if (linkedRequest.current) {
      linkedRequest.current.focus({ preventScroll: true });
      linkedRequest.current.scrollIntoView({ block: 'center' });
    } else {
      notify('이미 처리됐거나 취소된 친구 요청이에요.');
    }
  }, [requested, query.result.kind, query.checking, failure, filtering, expanded]);

  function change(person: Friend, accept: boolean) {
    const endpoint = '/api/friends/' + person.id + (accept ? '/accept' : '?accepted=' + (person.status === 'FRIEND'));
    void action.run(async signal => {
      try {
        await write(endpoint, accountId, signal, {method:accept ? 'POST' : 'DELETE'});
        if (signal.aborted) return;
        refreshInbox();
        remove('');
        if (accept) {
          setAccepted(person.id);
          setRequestsOpen(false);
        }
        if (person.id === selected) select('');
        notify(accept ? '친구가 됐어요. 이름을 눌러 대화하세요.' :
          person.status === 'FRIEND' ? '친구 관계를 해제했어요.' : '요청을 정리했어요.');
      } finally { if (!signal.aborted) query.reload(); }
    });
  }

  if (!verified) return null;
  if (query.result.kind === 'loading' && !preview && !adding) return <FriendsLoading />;
  const close = () => select('');
  const room = active && <Room space="친구 채팅" title={active.displayName}
    paused={communityOpen}
    onDraftChange={setHasDraft}
    audience={active.note ? '내 메모 · ' + active.note : '두 사람만 볼 수 있어요'}
    onRead={messageId => {
      // A receipt can arrive after another message, a room switch or a list refresh.
      // Only clear the exact snapshot that the server has acknowledged.
      if (unread(active) && active.unreadThrough !== messageId) {
        refresh(value => value + 1);
        return;
      }
      query.update(list => ({
        ...list, items: list.items.map(person => person.id === active.id && person.unreadThrough === messageId
          ? { ...person, unreadMessages: 0, unreadThrough: null } : person),
      }));
    }}
    path={'/api/friends/' + active.id + '/chat'} {...{ accountId, checkSession, close }} />;
  return <>
    <div className="team-page-heading chat-heading">
      <PageHeading>친구</PageHeading>
      <button type="button" className="friend-study-entry" onClick={() => {
        if (hasDraft && !window.confirm('이동하면 보내지 않은 메시지나 첨부가 사라져요. 같이 공부로 이동할까요?')) return;
        navigateTo(studyPath);
      }}>
        <svg aria-hidden="true" viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor"
          strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round">
          <path d="M12 7C9 5 6 4 2 5v14q5-1 10 2 5-3 10-2V5q-5-1-10 2v14" />
        </svg>같이 공부
      </button>
      <button className="chat-launch" type="button" onClick={() => {
        if (preview) { select(''); cheer(''); }
        add(true);
      }}><MobileIcon name="plus"/>친구 추가</button>
    </div>
    {notice && <p role="status" className="team-message">{notice}</p>}
    <RequestError error={action.error ?? failure}/>
    <div className="friends-grid">
      <section className="friend-list" aria-label="친구 목록" ref={listRef}>
        <header><h2>내 친구 <span>{preview?.length ?? (loaded ? contacts.length : '')}</span>
          {totalUnread > 0 && <small>안 읽은 메시지 <b>{totalUnread}</b></small>}
        </h2>
          {preview ? <span role="status">{selected || cheering ? '친구 확인 중…' : '업데이트 중…'}</span>
            : <button type="button" className="chat-link" aria-label="새로고침" title="새로고침"
                onClick={query.reload} disabled={query.checking}><MobileIcon name="refresh" /></button>}</header>
        {loaded && <CommunityEntry from="friends" {...{ accountId, checkSession, hasDraft }}
          onOpenChange={setCommunityOpen}
          refresh={() => refresh(value => value + 1)} />}
        {loaded && (people.length > 2 || totalUnread > 0 || filtering || search) && <div className="friend-filter">
          <label>
            <svg aria-hidden="true" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
              <circle cx="10" cy="10" r="7"/><path d="m15 15 6 6"/>
            </svg>
            <input type="search" ref={searchRef} aria-label="친구 이름·내 메모 검색" placeholder="이름·메모 검색"
              autoComplete="off" value={search} onChange={e => applyFilter(e.target.value, unreadOnly)} />
          </label>
          {(totalUnread > 0 || unreadOnly) && <button type="button" aria-pressed={unreadOnly}
            onClick={() => applyFilter(search, !unreadOnly)}>안 읽음</button>}
        </div>}
        {pending.length > 0 && <div className="friend-requests">
          <button type="button" className="friend-requests-toggle" aria-expanded={expanded}
            onClick={() => setRequestsOpen(!expanded)}>
            <MobileIcon name="addFriend" /><strong>친구 요청</strong>
            <span>{received > 0 && '받은 ' + received}
              {received > 0 && pending.length > received && ' · '}
              {pending.length > received && '보낸 ' + (pending.length - received)}</span>
            <MobileIcon name="right" />
          </button>
          <div hidden={!expanded}>
            {ordered.slice(0, requestLimit).map(p => <div key={p.id} role="group" aria-label={p.displayName + ' 친구 요청'}
              ref={p === linked ? linkedRequest : undefined} data-linked={p === linked || undefined} tabIndex={-1}>
              <strong>{p.displayName}</strong>
              <div className="friend-actions">
                {p.status === 'RECEIVED' ? <>
                  <button className="team-primary" disabled={action.busy} onClick={() => change(p,true)}>수락</button>
                  <button className="team-secondary" disabled={action.busy} onClick={() => change(p,false)}>거절</button>
                </> : <><span>응답 대기 중</span>
                  <button className="team-secondary" disabled={action.busy} onClick={() => change(p,false)}>요청 취소</button></>}
              </div>
            </div>)}
            {pending.length > requestLimit && <button className="friend-more" type="button" onClick={() => showMore('requests')}>
              요청 더 보기 · {pending.length - requestLimit}건 남음</button>}
          </div>
        </div>}
        {loaded && filtering && <div className="friend-result">
          <span role="status">{matches.length || pending.length ? '친구 ' + matches.length + '명' + (pending.length ? ' · 요청 ' + pending.length + '건' : '') :
            unreadOnly && !term ? '안 읽은 메시지가 없어요.' : '검색 결과가 없어요.'}</span>
          <button type="button" className="chat-link" onClick={() => { applyFilter('', false); searchRef.current?.focus(); }}>전체 보기</button>
        </div>}
        {!people.length && !filtering && query.result.kind === 'ready' &&
          <div className="friend-empty"><MobileIcon name="addFriend" />
            <p>친구 추가에서 링크나 QR 코드로 친구를 초대하세요.</p></div>}
        {visible.slice(0, contactLimit).map(p => <div className="friend-row" key={p.id}>
          <button type="button" className="friend-contact" aria-pressed={selected === p.id}
            aria-label={p.displayName + ' 님과 채팅' + (p.note ? ' · 내 메모 ' + p.note : '')}
            aria-describedby={unread(p) ? 'unread-' + p.id : undefined}
            title={p.displayName + ' 님과 채팅'}
            onClick={() => chooseChat(p.id)}>
            <span className="chat-avatar" aria-hidden="true">{[...p.displayName][0]}</span>
            <span>
              <span className="friend-name">
                <span>{p.displayName}</span>{mobile && <MobileIcon name="chat"/>}
                {unread(p) > 0 && <span className="new-messages" id={'unread-' + p.id} role="img"
                  aria-label={'안 읽은 메시지 ' + unread(p) + '건'}>{unread(p) > 99 ? '99+' : unread(p)}</span>}
              </span>
              {p.note && <small>{p.note}</small>}
            </span>
          </button>
          <button type="button" className="friend-cheer" data-sent={sentTo === p.id || undefined} aria-label={p.displayName + ' 님에게 응원'}
            aria-haspopup="dialog" disabled={action.busy} onClick={() => {
              if (preview) select('');
              remove(''); notify(''); setSentTo(''); cheer(p.id);
            }}>
            <CheerIcon name={sentTo === p.id ? 'check' : 'spark'} />응원
          </button>
          <button className="friend-manage" type="button" disabled={!!preview} aria-expanded={removing === p.id}
            aria-label={p.displayName+' 친구 관리'} onClick={() => { setConfirm(false); setNote(p.note ?? ''); remove(removing === p.id ? '' : p.id); }}>관리</button>
          {removing === p.id && <div className="friend-confirm">
            {confirm ? <>
            <p>친구를 해제하면 두 사람 모두 이 대화를 다시 열 수 없어요.</p>
            <div className="friend-actions">
              <button className="team-secondary" onClick={() => setConfirm(false)}>취소</button>
              <button className="team-danger" disabled={action.busy} onClick={() => change(p,false)}>친구 해제</button>
            </div>
            </> : <form onSubmit={event => {
              event.preventDefault();
              void action.run(async signal => {
                await write('/api/friends/' + p.id, accountId, signal, {method:'PATCH', body:JSON.stringify({note:note.trim() || null})});
                if (!signal.aborted) { remove(''); notify('친구 메모를 저장했어요.'); query.reload(); }
              });
            }}>
              <label>나만 보는 메모 (선택)<input value={note} onChange={e => setNote(e.target.value)} disabled={action.busy}
                maxLength={40} placeholder="예) 월요 독서 모임"/></label>
              <div className="friend-actions">
                <button className="team-primary" disabled={action.busy}>메모 저장</button>
                <button type="button" className="team-text-button team-danger-text" onClick={() => setConfirm(true)}>친구 해제</button>
              </div>
            </form>}
          </div>}
        </div>)}
        {matches.length > contactLimit && !preview && <button className="friend-more" type="button" onClick={() => showMore('contacts')}>
          친구 더 보기 · {matches.length - contactLimit}명 남음</button>}
      </section>
      {room ? <ChatDock label="친구 채팅" close={close} inline={!mobile}>{room}</ChatDock>
        : !mobile && <div className="friend-conversation"><div className="friend-placeholder">
          <span className="chat-symbol"><MobileIcon name="chat"/></span>
          {unreadChats.length ? <>
            <h2>안 읽은 대화</h2>
            <div className="friend-unread-chats">
              {unreadChats.map(person => <button key={person.id} type="button" disabled={!!removing || action.busy}
                aria-label={person.displayName + ' 님의 안 읽은 대화 ' + unread(person) + '건 열기'}
                onClick={() => chooseChat(person.id)}>
                <span aria-hidden="true" className="chat-avatar">{[...person.displayName][0]}</span>
                <strong>{person.displayName}</strong>
                <span className="unread-count">{unread(person) > 99 ? '99+' : unread(person)}</span>
                <MobileIcon name="right" />
              </button>)}
            </div>
          </> : <>
            <h2>둘만의 대화</h2>
            <p>{displayed.length ? '이름을 누르면 대화가 열려요. 응원은 친구의 알림함에 도착해요.' : '친구 요청이 수락되면 여기서 대화할 수 있어요.'}</p>
          </>}
        </div></div>}
    </div>
    {recipient && <FriendCheer key={recipient.id} friend={recipient} {...{accountId,checkSession}}
      close={() => cheer('')} sent={() => { cheer(''); setSentTo(recipient.id); notify(recipient.displayName + ' 님에게 응원을 보냈어요.'); }}
      unavailable={() => { remember(); cheer(''); notify('더 이상 이 친구에게 응원을 보낼 수 없어요.'); query.reload(); }} />}
    {adding && <AddFriend key={token ?? 'create'} {...{accountId,checkSession,token}} close={closeInvite}
      sent={() => { closeInvite(); applyFilter('', false); setRequestsOpen(true); notify('친구 요청을 보냈어요.'); query.reload(); }}/>}
  </>;
}
