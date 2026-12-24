import { QRCodeSVG } from 'qrcode.react';
import { clearFriendInvite, friendFragment, friendInvite } from '../../teamEntry';
import { useCallback, useEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { usePageQuery, useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { PageHeading } from '../../shared/ui/PageHeading';
import { RequestError } from '../../shared/ui/RequestError';
import { refreshInbox } from '../notice/InboxBadge';
import { ChatDock, readForViewer, Room } from './Chat';
import { FriendCheer } from './FriendCheer';
import { CheerIcon } from '../../shared/ui/CheerChoices';

type Friend = { id: string; displayName: string; note: string | null; status: 'FRIEND' | 'RECEIVED' | 'SENT' };
type Props = { accountId: string; checkSession: () => void };
const phone = matchMedia('(max-width:767px)');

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
        <QRCodeSVG value={link} size={192} marginSize={4} title="친구 초대 QR 코드"/>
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

export function FriendsPage({ accountId, checkSession, verified }: Props & { verified: boolean }) {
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
  const [selected, select] = useState(link?.[1] === 'chat' ? link[2] : '');
  const requested = link?.[1] === 'request' ? link[2] : '';
  const linkedRequest = useRef<HTMLDivElement>(null);
  const opened = useRef('');
  const [removing, remove] = useState('');
  const [cheering, cheer] = useState('');
  const [sentTo, setSentTo] = useState('');
  const [notice, notify] = useState('');
  const [tick, refresh] = useState(0);
  const read = useCallback((signal: AbortSignal) =>
    readForViewer<{ items: Friend[] }>('/api/friends', accountId, signal), [accountId]);
  const query = usePageQuery(read, verified, checkSession, true, tick);
  const action = useTeamAction(checkSession);
  const people = query.result.kind === 'ready' ? query.result.data.items : [];
  const contacts = people.filter(p => p.status === 'FRIEND');
  const requests = people.filter(p => p.status !== 'FRIEND');
  const active = contacts.find(p => p.id === selected);
  const recipient = contacts.find(p => p.id === cheering);
  useEffect(() => {
    if (!sentTo) return;
    const timer = window.setTimeout(() => setSentTo(''), 3000);
    return () => clearTimeout(timer);
  }, [sentTo]);
  const failure = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  useEffect(() => {
    if (!verified) return;
    const resize = () => setMobile(phone.matches);
    phone.addEventListener('change', resize);
    const timer = window.setInterval(() => { if (!document.hidden) refresh(v => v + 1); }, 12000);
    return () => { window.clearInterval(timer); phone.removeEventListener('change', resize); };
  }, [verified]);
  useEffect(() => {
    if (selected && !active && query.result.kind === 'ready') { select(''); notify('친구 목록이 변경됐어요.'); }
  }, [selected, active, query.result.kind]);
  useEffect(() => {
    if (cheering && !recipient && query.result.kind === 'ready') { cheer(''); notify('친구 목록이 변경됐어요.'); }
  }, [cheering, recipient, query.result.kind]);
  useEffect(() => {
    if (!requested || opened.current === requested || query.result.kind !== 'ready' || query.checking || failure) return;
    opened.current = requested;
    if (linkedRequest.current) {
      linkedRequest.current.focus({ preventScroll: true });
      linkedRequest.current.scrollIntoView({ block: 'center' });
    } else {
      notify('이미 처리됐거나 취소된 친구 요청이에요.');
    }
  }, [requested, query.result.kind, query.checking, failure]);

  function change(person: Friend, accept: boolean) {
    const endpoint = '/api/friends/' + person.id + (accept ? '/accept' : '?accepted=' + (person.status === 'FRIEND'));
    void action.run(async signal => {
      try {
        await write(endpoint, accountId, signal, {method:accept ? 'POST' : 'DELETE'});
        if (signal.aborted) return;
        refreshInbox();
        remove('');
        if (person.id === selected) select('');
        notify(accept ? '친구가 됐어요. 이름을 눌러 대화하세요.' :
          person.status === 'FRIEND' ? '친구 관계를 해제했어요.' : '요청을 정리했어요.');
      } finally { if (!signal.aborted) query.reload(); }
    });
  }

  if (!verified) return null;
  const close = () => select('');
  const room = active && <Room space="친구 채팅" title={active.displayName}
    audience={active.note ? '내 메모 · ' + active.note : '두 사람만 볼 수 있어요'}
    path={'/api/friends/' + active.id + '/chat'} {...{ accountId, checkSession, close }} />;
  return <>
    <div className="team-page-heading chat-heading">
      <PageHeading>친구</PageHeading>
      <button className="chat-launch" type="button" onClick={() => add(true)}><MobileIcon name="plus"/>친구 추가</button>
    </div>
    {notice && <p role="status" className="team-message">{notice}</p>}
    <RequestError error={action.error ?? failure}/>
    <div className="friends-grid">
      <section className="friend-list" aria-label="친구 목록">
        <header><h2>내 친구 <span>{contacts.length}</span></h2>
          <button type="button" className="chat-link" onClick={query.reload} disabled={query.checking}>새로고침</button></header>
        {query.result.kind === 'loading' && <p role="status">친구를 불러오는 중이에요.</p>}
        {requests.length > 0 && <div className="friend-requests">
          <h3>친구 요청</h3>
          {requests.map(p => <div key={p.id} role="group" aria-label={p.displayName + ' 친구 요청'}
            ref={requested === p.id && p.status === 'RECEIVED' ? linkedRequest : undefined}
            tabIndex={requested === p.id && p.status === 'RECEIVED' ? -1 : undefined}>
            <strong>{p.displayName}</strong>
            <div className="friend-actions">
              {p.status === 'RECEIVED' ? <>
                <button className="team-primary" disabled={action.busy} onClick={() => change(p,true)}>수락</button>
                <button className="team-secondary" disabled={action.busy} onClick={() => change(p,false)}>거절</button>
              </> : <><span>응답 대기 중</span>
                <button className="team-secondary" disabled={action.busy} onClick={() => change(p,false)}>요청 취소</button></>}
            </div>
          </div>)}
        </div>}
        {!people.length && query.result.kind === 'ready' &&
          <p>친구 추가에서 링크나 QR 코드로 친구를 초대하세요.</p>}
        {contacts.map(p => <div className="friend-row" key={p.id}>
          <button type="button" className="friend-contact" aria-pressed={active?.id === p.id}
            title={p.displayName + ' 님과 채팅'}
            onClick={() => {select(p.id);notify('');remove('');}}>
            <span className="chat-avatar" aria-hidden="true">{[...p.displayName][0]}</span>
            <span>{p.displayName}{p.note && <small>{p.note}</small>}</span>
          </button>
          <button type="button" className="friend-cheer" data-sent={sentTo === p.id || undefined} aria-label={p.displayName + ' 님에게 응원'}
            aria-haspopup="dialog" disabled={action.busy} onClick={() => { remove(''); notify(''); setSentTo(''); cheer(p.id); }}>
            <CheerIcon name={sentTo === p.id ? 'check' : 'spark'} />응원
          </button>
          <button className="friend-manage" type="button" aria-expanded={removing === p.id}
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
      </section>
      {room ? <ChatDock label="친구 채팅" close={close} inline={!mobile}>{room}</ChatDock>
        : !mobile && <div className="friend-conversation"><div className="friend-placeholder">
          <span className="chat-symbol"><MobileIcon name="chat"/></span><h2>둘만의 대화</h2>
          <p>{contacts.length ? '이름을 누르면 대화가 열려요. 응원은 친구의 알림함에 도착해요.' : '친구 요청이 수락되면 여기서 대화할 수 있어요.'}</p>
        </div></div>}
    </div>
    {recipient && <FriendCheer key={recipient.id} friend={recipient} {...{accountId,checkSession}}
      close={() => cheer('')} sent={() => { cheer(''); setSentTo(recipient.id); notify(recipient.displayName + ' 님에게 응원을 보냈어요.'); }}
      unavailable={() => { cheer(''); notify('더 이상 이 친구에게 응원을 보낼 수 없어요.'); query.reload(); }} />}
    {adding && <AddFriend key={token ?? 'create'} {...{accountId,checkSession,token}} close={closeInvite}
      sent={() => { closeInvite(); notify('친구 요청을 보냈어요.'); query.reload(); }}/>}
  </>;
}
