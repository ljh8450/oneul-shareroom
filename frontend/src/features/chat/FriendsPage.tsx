import { useCallback, useEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { PageHeading } from '../../shared/ui/PageHeading';
import { RequestError } from '../../shared/ui/RequestError';
import { ChatDock, readForViewer, Room } from './Chat';

type Friend = { id: string; displayName: string; codeSuffix: string; status: 'FRIEND' | 'RECEIVED' | 'SENT' };
type Props = { accountId: string; checkSession: () => void };
const phone = matchMedia('(max-width:767px)');

function AddFriend({ accountId, checkSession, close, sent }: Props & { close: () => void; sent: () => void }) {
  const box = useRef<HTMLDialogElement>(null);
  const code = useRef<HTMLTextAreaElement>(null);
  const [value, setValue] = useState('');
  const [hint, setHint] = useState('');
  const action = useTeamAction(checkSession);
  useEffect(() => {
    const dialog = box.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);
  const peer = value.trim().toLowerCase();
  const error = action.error instanceof TeamApiError && action.error.status === 409
    ? '이미 친구이거나 요청이 진행 중이에요. 목록을 확인하세요.'
    : action.error instanceof TeamApiError && [400,404].includes(action.error.status)
      ? '친구의 계정 ID를 다시 확인해 주세요.' : action.error ? teamErrorMessage(action.error) : '';
  return <dialog className="team-dialog friend-add" ref={box} aria-label="친구 추가" onCancel={close}>
    <h2>친구 추가</h2>
    <p>서로 계정 ID를 교환하고 요청을 수락하면 둘만의 채팅을 시작할 수 있어요.</p>
    <label>내 계정 ID<textarea rows={2} readOnly ref={code} value={accountId} onClick={e => e.currentTarget.select()} /></label>
    <button className="chat-link" type="button" onClick={async () => {
      try { await navigator.clipboard.writeText(accountId); setHint('복사했어요.'); }
      catch { code.current?.select(); setHint('선택한 ID를 직접 복사하세요.'); }
    }}>내 ID 복사</button> <small role="status">{hint}</small>
    <form onSubmit={event => {
      event.preventDefault();
      if (!peer || peer === accountId) return;
      void action.run(async signal => {
        await write('/api/friends', accountId, signal, {method:'POST',body:JSON.stringify({accountId:peer})});
        if (!signal.aborted) sent();
      });
    }}>
      <label>친구 계정 ID<input value={value} onChange={e => {setValue(e.target.value);action.setError(null);}}
        required maxLength={64} autoComplete="off" placeholder="친구에게 받은 ID 붙여넣기"/></label>
      {(peer === accountId || error) && <p role="alert">{peer === accountId ? '내 ID는 추가할 수 없어요.' : error}</p>}
      <div className="friend-actions">
        <button type="button" className="team-secondary" onClick={close}>취소</button>
        <button type="submit" className="team-primary" disabled={action.busy || !peer || peer === accountId}>요청 보내기</button>
      </div>
    </form>
  </dialog>;
}

export function FriendsPage({ accountId, checkSession }: Props) {
  const [mobile, setMobile] = useState(phone.matches);
  const [adding, add] = useState(false);
  const [selected, select] = useState('');
  const [removing, remove] = useState('');
  const [notice, notify] = useState('');
  const [tick, refresh] = useState(0);
  const read = useCallback((signal: AbortSignal) =>
    readForViewer<{ items: Friend[] }>('/api/friends', accountId, signal), [accountId]);
  const query = useTeamQuery(read, true, checkSession, true, tick);
  const action = useTeamAction(checkSession);
  const people = query.result.kind === 'ready' ? query.result.data.items : [];
  const contacts = people.filter(p => p.status === 'FRIEND');
  const requests = people.filter(p => p.status !== 'FRIEND');
  const active = contacts.find(p => p.id === selected);
  const failure = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  useEffect(() => {
    const resize = () => setMobile(phone.matches);
    phone.addEventListener('change', resize);
    const timer = window.setInterval(() => { if (!document.hidden) refresh(v => v + 1); }, 12000);
    return () => { window.clearInterval(timer); phone.removeEventListener('change', resize); };
  }, []);
  useEffect(() => {
    if (selected && !active && query.result.kind === 'ready') { select(''); notify('친구 목록이 변경됐어요.'); }
  }, [selected, active, query.result.kind]);

  function change(person: Friend, accept: boolean) {
    const endpoint = '/api/friends/' + person.id + (accept ? '/accept' : '?accepted=' + (person.status === 'FRIEND'));
    void action.run(async signal => {
      try {
        await write(endpoint, accountId, signal, {method:accept ? 'POST' : 'DELETE'});
        if (signal.aborted) return;
        remove('');
        if (person.id === selected) select('');
        notify(accept ? '친구가 됐어요. 이름을 눌러 대화하세요.' :
          person.status === 'FRIEND' ? '친구 관계를 해제했어요.' : '요청을 정리했어요.');
      } finally { if (!signal.aborted) query.reload(); }
    });
  }

  const close = () => select('');
  const room = active && <Room space="친구 채팅" title={active.displayName}
    audience={'두 사람만 볼 수 있어요 · ID 끝자리 ' + active.codeSuffix}
    path={'/api/friends/' + active.id + '/chat'} {...{ accountId, checkSession, close }} />;
  return <>
    <div className="team-page-heading chat-heading">
      <PageHeading>친구 채팅</PageHeading>
      <button className="chat-launch" type="button" onClick={() => add(true)}><MobileIcon name="plus"/>친구 추가</button>
    </div>
    {notice && <p role="status" className="team-message">{notice}</p>}
    <RequestError error={action.error ?? failure}/>
    <div className="friends-grid">
      <section className="friend-list" aria-label="친구 목록">
        <header><h2>친구 <span>{contacts.length}</span></h2>
          <button type="button" className="chat-link" onClick={query.reload} disabled={query.checking}>새로고침</button></header>
        {query.result.kind === 'loading' && <p role="status">친구를 불러오는 중이에요.</p>}
        {requests.length > 0 && <div className="friend-requests">
          <h3>친구 요청</h3>
          {requests.map(p => <div key={p.id}>
            <strong>{p.displayName}</strong> <small>· {p.codeSuffix}</small>
            <div className="friend-actions">
              {p.status === 'RECEIVED' ? <>
                <button className="team-primary" disabled={action.busy} onClick={() => change(p,true)}>수락</button>
                <button className="team-secondary" disabled={action.busy} onClick={() => change(p,false)}>거절</button>
              </> : <><span>응답 대기 중</span>
                <button className="team-secondary" disabled={action.busy} onClick={() => change(p,false)}>요청 취소</button></>}
            </div>
          </div>)}
        </div>}
        {!contacts.length && query.result.kind === 'ready' &&
          <p>친구 추가에서 내 ID를 공유하거나 친구에게 요청을 보내세요.</p>}
        {contacts.map(p => <div className="friend-row" key={p.id}>
          <button type="button" className="friend-contact" aria-pressed={active?.id === p.id}
            onClick={() => {select(p.id);notify('');remove('');}}>
            <span className="chat-avatar" aria-hidden="true">{[...p.displayName][0]}</span>
            <span>{p.displayName}<small>ID 끝자리 {p.codeSuffix}</small></span>
          </button>
          <button className="friend-manage" type="button" aria-expanded={removing === p.id}
            aria-label={p.displayName+' 친구 관리'} onClick={() => remove(removing === p.id ? '' : p.id)}>•••</button>
          {removing === p.id && <div className="friend-confirm">
            <p>친구를 해제하면 두 사람 모두 이 대화를 다시 열 수 없어요.</p>
            <div className="friend-actions">
              <button className="team-secondary" onClick={() => remove('')}>취소</button>
              <button className="team-danger" disabled={action.busy} onClick={() => change(p,false)}>친구 해제</button>
            </div>
          </div>}
        </div>)}
      </section>
      {mobile ? room && <ChatDock label="친구 채팅" close={close}>{room}</ChatDock>
        : <div className="friend-conversation">{room ?? <div className="friend-placeholder">
          <span className="chat-symbol"><MobileIcon name="chat"/></span><h2>둘만의 대화</h2>
          <p>{contacts.length ? '왼쪽에서 대화할 친구를 선택하세요.' : '친구 요청이 수락되면 여기서 대화할 수 있어요.'}</p>
        </div>}</div>}
    </div>
    {adding && <AddFriend {...{accountId,checkSession}} close={() => add(false)}
      sent={() => { add(false); notify('친구 요청을 보냈어요.'); query.reload(); }}/>}
  </>;
}
