import { lazy, Suspense, useEffect, useRef, useState } from 'react';

const Panel = lazy(() => import('./MeetingCallPanel').then(m => ({ default: m.MeetingCallPanel })));

export function InstantCall({ accountId, room, title, peerName, checkSession }: {
  accountId: string; room: string; title: string; peerName: (id: string) => string; checkSession: () => void;
}) {
  const [open, setOpen] = useState(false);
  const box = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    if (open) box.current?.showModal();
  }, [open]);
  return <>
    <button className="team-secondary instant-trigger" type="button" aria-haspopup="dialog"
      onClick={() => setOpen(true)}>{title}</button>
    {open && <dialog ref={box} className="instant-room" aria-label={title}
      onClose={() => setOpen(false)}>
      <button className="team-text-button" type="button" onClick={() => box.current?.close()}>닫기</button>
      <p className="team-meta">상대도 같은 통화에 참여하면 연결돼요. 이 창을 닫으면 내 통화가 끝나요.</p>
      <Suspense fallback={<p>통화를 준비하고 있어요.</p>}>
        <Panel instant room={room} title={title} verified {...{ accountId, peerName, checkSession }} />
      </Suspense>
    </dialog>}
  </>;
}
