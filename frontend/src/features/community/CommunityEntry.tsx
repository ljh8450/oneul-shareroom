import { useLayoutEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import type { CommunityBoard } from './CommunityBoard';
import './community-entry.css';

export type BoardProps = {
  accountId: string;
  checkSession: () => void;
  from: 'friends' | 'teams' | 'leader';
  teamId?: string;
  refresh?: () => void;
  hasDraft?: boolean;
};

export function CommunityEntry({onOpenChange, ...props}: BoardProps & {onOpenChange?: (open: boolean) => void}) {
  const [open, setOpen] = useState(false);
  const [failed, setFailed] = useState(false);
  const [Board, setBoard] = useState<typeof CommunityBoard>();
  const from = props.from;
  const dialog = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    if (!open) return;
    const element = dialog.current!;
    element.showModal();
    onOpenChange?.(true);
    return () => { element.close(); onOpenChange?.(false); };
  }, [open, onOpenChange]);
  function show() {
    setOpen(true);
    setFailed(false);
    if (!Board) void import('./CommunityBoard').then(module => setBoard(() => module.CommunityBoard))
      .catch(() => setFailed(true));
  }
  const close = () => setOpen(false);
  return <>
    <button type="button" className="community-entry" aria-haspopup="dialog" onClick={show}>
      <svg width="31" height="32" viewBox="0 0 34 34" fill="none" aria-hidden="true">
        <g transform="rotate(-11 14 17)">
          <rect x="3" y="5" width="19" height="24" rx="4" fill="#f4bb69" />
          <path d="M8 12h9M8 16h6" stroke="#875d2d" strokeWidth="1.6" strokeLinecap="round" />
        </g>
        <g transform="rotate(9 22 18)">
          <rect x="12" y="7" width="19" height="24" rx="4" fill="#14785e" />
          <path d="M17 14h9M17 18h7M17 22h5" stroke="white" strokeWidth="1.6" strokeLinecap="round" />
        </g>
      </svg>
      <span><strong>{from === 'leader' ? '스터디 팀원 모집하기' : from === 'teams' ? '스터디 팀 찾기' : '공부 친구 찾기'}</strong>
        <small>커뮤니티 모집 게시판</small></span>
      <MobileIcon name="right" />
    </button>
    {open && <dialog className="community-dialog" aria-label="커뮤니티 모집 게시판" ref={dialog}
      onCancel={event => { event.preventDefault(); if (!event.currentTarget.querySelector('[aria-busy=true]')) close(); }}>
      {Board ? <Board {...props} close={close} /> :
        <div className="community-loading">
          {failed ? <p role="alert">게시판을 불러오지 못했어요. 연결을 확인하고 다시 열어 주세요.</p>
            : <p role="status">게시판을 불러오고 있어요.</p>}
          <button type="button" className="team-secondary" onClick={close}>닫기</button>
        </div>}
    </dialog>}
  </>;
}
