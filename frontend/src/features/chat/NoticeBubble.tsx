import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { RichText } from '../RichText';

type Position = { x: number; y: number; touch: boolean };
type Press = Position & { pointer: number; timer: number };
const interactive = (target: EventTarget) => target instanceof Element && !!target.closest('a,button,input,textarea');
const holdTime = 500;
const movementLimit = 10;

export function NoticeBubble({ text, disabled, select }: {
  text: string; disabled: boolean; select: () => void;
}) {
  const press = useRef<Press | null>(null);
  const [menu, setMenu] = useState<Position | null>(null);
  const cancel = useCallback(() => {
    if (!press.current) return;
    clearTimeout(press.current.timer);
    press.current = null;
    window.removeEventListener('blur', cancel);
    document.removeEventListener('scroll', cancel, true);
  }, []);
  useEffect(() => cancel, [cancel]);

  return <>
    <div className="chat-bubble chat-actionable" role="group" tabIndex={0} aria-haspopup="dialog"
      aria-label="메시지" aria-description="길게 누르거나 마우스 오른쪽 버튼 또는 Shift+F10으로 메시지 메뉴 열기"
      aria-keyshortcuts="Shift+F10 Enter"
      onPointerDown={event => {
        cancel();
        if (!event.isPrimary || event.pointerType === 'mouse' || event.button !== 0 || interactive(event.target)) return;
        const position = { x: event.clientX, y: event.clientY, touch: true };
        const timer = window.setTimeout(() => {
          cancel();
          setMenu(position);
        }, holdTime);
        press.current = { ...position, pointer: event.pointerId, timer };
        window.addEventListener('blur', cancel);
        document.addEventListener('scroll', cancel, true);
      }}
      onPointerMove={event => {
        const p = press.current;
        if (p && p.pointer === event.pointerId && Math.hypot(event.clientX - p.x, event.clientY - p.y) > movementLimit) cancel();
      }}
      onPointerUp={cancel} onPointerCancel={cancel}
      onContextMenu={event => {
        if (interactive(event.target) || window.getSelection()?.toString()) return;
        event.preventDefault();
        if (press.current || (event.nativeEvent as PointerEvent).pointerType === 'touch') return;
        setMenu({ x: event.clientX, y: event.clientY, touch: false });
      }}
      onKeyDown={event => {
        if (event.target !== event.currentTarget || event.repeat) return;
        if (event.key === 'Enter' || event.key === 'ContextMenu' || (event.key === 'F10' && event.shiftKey)) {
          event.preventDefault();
          const rect = event.currentTarget.getBoundingClientRect();
          setMenu({ x: rect.left, y: rect.bottom, touch: false });
        }
      }}>
      <RichText text={text} />
    </div>
    {menu && <MessageActions position={menu} text={text} disabled={disabled}
      close={() => setMenu(null)} select={select} />}
  </>;
}

function MessageActions({ position, text, disabled, close, select }: {
  position: Position; text: string; disabled: boolean; close: () => void; select: () => void;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  const [manualCopy, setManualCopy] = useState(false);
  useLayoutEffect(() => {
    const box = ref.current!;
    box.showModal();
    return () => box.close();
  }, []);
  useLayoutEffect(() => {
    if (position.touch) return;
    const box = ref.current!;
    function place() {
      box.style.left = Math.max(8, Math.min(position.x, innerWidth - box.offsetWidth - 8)) + 'px';
      box.style.top = Math.max(8, Math.min(position.y, innerHeight - box.offsetHeight - 8)) + 'px';
    }
    place();
    window.addEventListener('resize', place);
    return () => window.removeEventListener('resize', place);
  }, [position, manualCopy]);

  return <dialog ref={ref} className="chat-actions" data-touch={position.touch || undefined}
    aria-label="메시지 메뉴"
    onCancel={event => { event.preventDefault(); close(); }}
    onPointerDown={event => { if (event.target === event.currentTarget) close(); }}>
    <div className="chat-action-list">
      <div className="chat-excerpt">{text}</div>
      <button type="button" disabled={disabled} onClick={() => { close(); select(); }}>
        <MobileIcon name="bell" />공지로 등록
      </button>
      <button type="button" onClick={async () => {
        try { await navigator.clipboard.writeText(text); close(); }
        catch { setManualCopy(true); }
      }}>
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true">
          <rect x="8" y="8" width="13" height="13" rx="3"/><path d="M16 5a2 2 0 0 0-2-2H6a3 3 0 0 0-3 3v8a2 2 0 0 0 2 2"/>
        </svg>메시지 복사
      </button>
      {manualCopy && <textarea readOnly autoFocus aria-label="복사할 메시지" value={text} onFocus={e => e.currentTarget.select()} />}
      <button type="button" className="chat-action-cancel" onClick={close}>취소</button>
    </div>
  </dialog>;
}
