import { useEffect, useId, useRef } from 'react';
import type { FormEvent, ReactNode } from 'react';
import { RequestError } from './RequestError';

export function ConfirmationDialog({ title, description, confirm, button, close, busy, error, destructive = true }: {
  title: string; description: ReactNode; confirm: (event: FormEvent) => void;
  button: string; close: () => void; busy: boolean; error: unknown; destructive?: boolean;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const dialogTitle = useId();
  useEffect(() => {
    const node = dialog.current;
    const trigger = document.activeElement;
    node?.showModal();
    return () => {
      node?.close();
      if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus();
    };
  }, []);
  return <dialog className="team-dialog" ref={dialog} aria-labelledby={dialogTitle} onCancel={event => {
    event.preventDefault();
    if (!busy) close();
  }}>
    <h2 id={dialogTitle}>{title}</h2>
    <p>{description}</p>
    <RequestError error={error} />
    <form className="team-actions" onSubmit={confirm}>
      <button className="team-secondary" type="button" autoFocus disabled={busy} onClick={close}>돌아가기</button>
      <button className={destructive ? 'team-danger' : 'team-primary'} disabled={busy}>{busy ? '처리 중' : button}</button>
    </form>
  </dialog>;
}
