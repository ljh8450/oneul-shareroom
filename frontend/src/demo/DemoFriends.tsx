import { useLayoutEffect, useRef, useState } from 'react';
import { MobileIcon } from '../MobileIcon';
import { Sheet } from './Sheets';
import { connect, markChat, send, updateFriend, type Contact } from './social';
import { Badge, blank, Directory, Empty, NameSheet, type Controls } from './SocialControls';

type Dialog = { action: '응원' | '관리'; friend: Contact };

export function DemoFriends({ data, view, save, show }: Controls) {
  const [adding, setAdding] = useState(false);
  const [dialog, setDialog] = useState<Dialog>();
  const friends = data.people.filter(p => !p.pending);
  const requests = data.people.filter(p => p.pending);
  const messages = data.notices.filter(n => n.kind === '채팅' && n.unread);
  const count = (friend: Contact) => messages.filter(n => n.source === friend.name).length;
  const selected = friends.find(p => p.name === view.chat);
  const visible = view.unread ? friends.filter(count) : friends;

  function answer(name: string, accept: boolean) {
    const next = connect(data, name, accept);
    if (next === data) return '다른 이름을 입력해 주세요.';
    save(next, accept ? name + ' 님과 친구가 되었어요.' : '친구 요청을 거절했어요.');
    if (accept) show({ friends: blank, unread: false, requests: false, chat: '' });
  }

  return <>
    <div className="row">
      <h2>친구</h2>
      <button className="action" onClick={() => setAdding(true)}><MobileIcon name="addFriend" />친구 추가</button>
    </div>
    <div className={'conversations' + (selected ? ' active' : '')}>
      <section className="block contacts">
        <h3>내 친구 <span>{friends.length}</span><small>안 읽은 메시지 <em>{messages.length}</em></small></h3>
        {!!requests.length && <>
          <button className="request-toggle" aria-expanded={view.requests} onClick={() => show({ requests: !view.requests })}>
            <MobileIcon name="addFriend" />친구 요청 <small>받은 {requests.length}</small><MobileIcon name="right" />
          </button>
          {view.requests && requests.map(p => <div className="directory-link" role="group" aria-label={p.name + ' 친구 요청'} key={p.name}>
            <b>{p.name}</b>
            <button className="action solid" onClick={() => answer(p.name, true)}>수락</button>
            <button className="action" onClick={() => answer(p.name, false)}>거절</button>
          </div>)}
        </>}
        {!friends.length ? <Empty icon="addFriend" title="아직 등록한 친구가 없어요">
          <p>친구를 추가하고 대화를 시작해 보세요.</p>
        </Empty> : <Directory label="친구" always items={visible} describe={p => p.name + ' ' + p.note} hint="친구 이름·내 메모 검색"
          memory={{ state: view.friends, change: friends => show({ friends }) }}
          extra={<button className="action" aria-pressed={view.unread}
            onClick={() => show({ unread: !view.unread, friends: { ...view.friends, page: 0 } })}>안 읽음</button>}>
          {p => <div key={p.name} className="contact">
            <button className="contact-name" aria-label={p.name + ' 님과 채팅' + (p.note ? ' · 내 메모 ' + p.note : '')}
              aria-pressed={p === selected} onClick={() => {
                save(markChat(data, p.name));
                show({ chat: p.name });
              }}>
              <Badge name={p.name} round />
              <span><b>{p.name} <MobileIcon name="chat" /></b>{p.note && <small>{p.note}</small>}</span>
              {!!count(p) && <span className="count" aria-label={'안 읽은 메시지 ' + count(p) + '건'}>{count(p)}</span>}
            </button>
            <button className="action" aria-label={p.name + ' 님에게 응원'} onClick={() => setDialog({ action: '응원', friend: p })}>
              <MobileIcon name="heart" />응원
            </button>
            <button className="manage" aria-label={p.name + ' 친구 관리'} onClick={() => setDialog({ action: '관리', friend: p })}>관리</button>
          </div>}
        </Directory>}
      </section>
      <div className="block conversation">
        {selected ? <Chat key={selected.name} friend={selected} close={() => show({ chat: '' })}
          submit={text => save(send(data, selected, text))} cheer={() => setDialog({ action: '응원', friend: selected })} />
          : <Empty icon="chat" title="둘만의 대화">
            <p>{friends.length ? '이름을 누르면 대화가 열려요.' : '친구를 추가하면 대화를 나눌 수 있어요.'}</p>
          </Empty>}
      </div>
    </div>
    {adding && <NameSheet title="친구 추가" label="친구 이름" hint="예) 다온" submit="친구 요청 보내기"
      close={() => setAdding(false)} save={name => answer(name, true)}>
      <p>가상의 이름을 입력해 보세요. 체험 친구가 요청을 바로 수락해요.</p>
    </NameSheet>}
    {dialog && <FriendSheet {...dialog} close={() => setDialog(undefined)}
      note={text => {
        save(updateFriend(data, { ...dialog.friend, note: text }), '친구 메모를 저장했어요.');
        show({ friends: blank, unread: false });
      }}
      cheer={text => save(send(data, dialog.friend, text, true), '응원 답장이 알림함에 도착했어요.')} />}
  </>;
}

function FriendSheet({ action, friend, note, cheer, close }: Dialog & {
  close: () => void; note: (text: string) => void; cheer: (text: string) => void;
}) {
  const [memo, setMemo] = useState(friend.note);
  return <Sheet title={friend.name + ' 님 ' + action} close={close}>
    {action === '관리' ? <form onSubmit={e => { e.preventDefault(); note(memo.trim()); close(); }}>
      <label>나만 보는 메모<input maxLength={40} value={memo} placeholder="예) 독서 모임" onChange={e => setMemo(e.target.value)} /></label>
      <button className="primary wide">메모 저장</button>
    </form> : <>
      <p>친구에게 전할 응원을 골라 보세요.</p>
      {['오늘도 잘하고 있어요!', '조금만 더 힘내요!', '함께해서 든든해요!'].map(text =>
        <button className="cheer-option secondary wide" key={text} onClick={() => { cheer(text); close(); }}>
          <MobileIcon name="heart" />{text}
        </button>)}
    </>}
  </Sheet>;
}

function Chat({ friend, close, submit, cheer }: {
  friend: Contact; close: () => void; submit: (text: string) => void; cheer: () => void;
}) {
  const [value, setValue] = useState('');
  const log = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => { if (log.current) log.current.scrollTop = log.current.scrollHeight; }, [friend.messages]);
  return <>
    <div className="row">
      <button className="icon back" aria-label="채팅 닫기" onClick={close}><MobileIcon name="right" /></button>
      <strong>{friend.name}</strong>
      <button className="icon" aria-label="대화에서 응원" onClick={cheer}><MobileIcon name="heart" /></button>
    </div>
    <div className="messages" role="log" ref={log} aria-label={friend.name + ' 님과 대화'}>
      {friend.messages.map((m, i) => <div key={i} className={m.mine ? 'mine' : undefined}>
        <small>{m.mine ? '나' : friend.name}</small><div>{m.text}</div>
      </div>)}
    </div>
    <form className="compose" onSubmit={e => {
      e.preventDefault();
      if (!value.trim()) return;
      submit(value);
      setValue('');
    }}>
      <input placeholder="메시지 입력" aria-label="메시지" autoComplete="off" maxLength={300} value={value} onChange={e => setValue(e.target.value)} />
      <button className="action solid" disabled={!value.trim()}>보내기</button>
    </form>
  </>;
}
