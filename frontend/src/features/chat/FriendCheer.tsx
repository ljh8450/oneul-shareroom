import { useEffect, useRef, useState } from 'react';
import { TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { CheerChoices, CheerIcon, cheerPhrases } from '../../shared/ui/CheerChoices';
import './friendCheer.css';

export function FriendCheer({ accountId, checkSession, friend, close, sent, unavailable }: {
  accountId: string; checkSession: () => void;
  friend: { id: string; displayName: string; note: string | null };
  close: () => void; sent: () => void; unavailable: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [phrase, say] = useState(cheerPhrases[0]);
  const action = useTeamAction(checkSession);
  const pending = useRef<{ phrase: string; key: string } | null>(null);
  useEffect(() => {
    const box = dialog.current!;
    box.showModal();
    return () => box.close();
  }, []);

  function send() {
    void action.run(async signal => {
      const path = '/api/friends/' + friend.id + '/chat';
      const body = (phrase === cheerPhrases[0] ? '✨ ' : '🏆 ') + phrase;
      const key = pending.current?.phrase === phrase ? pending.current.key : crypto.randomUUID();
      // Reuse the original key after a lost response, even if the dialog has been reopened.
      const intent = await pendingWrite(accountId, path + '#cheer', body, key);
      if (signal.aborted) return;
      pending.current = { phrase, key: intent.key };
      try {
        await write(path, accountId, signal, { method: 'POST', headers: { 'Idempotency-Key': intent.key },
          body: JSON.stringify({ body }) });
        intent.complete();
        if (!signal.aborted) sent();
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError && [403, 404].includes(error.status)) {
          intent.complete();
          unavailable();
          return;
        }
        throw error;
      }
    });
  }

  return <dialog ref={dialog} className="team-dialog friend-cheer-dialog" aria-labelledby="friend-cheer-title"
    aria-describedby="friend-cheer-scope" onCancel={event => { event.preventDefault(); if (!action.busy) close(); }}>
    <h2 id="friend-cheer-title">{friend.displayName} 님에게 응원</h2>
    {friend.note && <small>내 메모 · {friend.note}</small>}
    <p id="friend-cheer-scope">둘만 보는 친구 채팅으로 보내요.</p>
    <fieldset className="meeting-plain" disabled={action.busy}>
      <CheerChoices phrase={phrase} say={value => { say(value); action.setError(null); }} />
      {action.error != null && <p className="team-error" role="alert">{teamErrorMessage(action.error)}</p>}
      <div className="team-actions">
        <button type="button" className="team-secondary" onClick={close}>취소</button>
        <button type="button" className="team-primary" onClick={send} aria-label={action.error ? '다시 보내기' : '응원 보내기'}>
          {action.busy ? <span className="spinner" role="status" aria-label="응원 보내는 중" />
            : <><CheerIcon name="send" />{action.error ? '다시 보내기' : '응원 보내기'}</>}
        </button>
      </div>
    </fieldset>
  </dialog>;
}
