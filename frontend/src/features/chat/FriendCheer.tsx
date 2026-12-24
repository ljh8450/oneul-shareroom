import { useEffect, useRef, useState } from 'react';
import { TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { CheerChoices, CheerIcon, cheerText } from '../../shared/ui/CheerChoices';
import './friendCheer.css';

export function FriendCheer({ accountId, checkSession, friend, close, sent, unavailable }: {
  accountId: string; checkSession: () => void;
  friend: { id: string; displayName: string; note: string | null };
  close: () => void; sent: () => void; unavailable: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [phrase, say] = useState(cheerText.CHEER);
  const action = useTeamAction(checkSession);
  const pending = useRef<{ phrase: string; key: string } | null>(null);
  useEffect(() => {
    const box = dialog.current!;
    box.showModal();
    return () => box.close();
  }, []);

  function send() {
    void action.run(async signal => {
      const path = '/api/friends/' + friend.id + '/cheers';
      const body = JSON.stringify({ phrase: phrase === cheerText.CHEER ? 'CHEER' : 'CONGRATS' });
      const key = pending.current?.phrase === phrase ? pending.current.key : crypto.randomUUID();
      // Reuse the original key after a lost response, even if the dialog has been reopened.
      const intent = await pendingWrite(accountId, path, body, key);
      if (signal.aborted) return;
      pending.current = { phrase, key: intent.key };
      try {
        await write(path, accountId, signal, { method: 'POST', headers: { 'Idempotency-Key': intent.key }, body });
        intent.complete();
        if (!signal.aborted) sent();
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError) {
          if (error.status === 404 || (error.status === 403 && error.code !== 'CSRF_INVALID')) {
            intent.complete();
            unavailable();
            return;
          }
          if (error.code === 'IDEMPOTENCY_KEY_REUSED') {
            intent.complete();
            pending.current = null;
          }
        }
        throw error;
      }
    });
  }

  return <dialog ref={dialog} className="team-dialog friend-cheer-dialog" aria-labelledby="friend-cheer-title"
    aria-describedby="friend-cheer-scope" onCancel={event => { event.preventDefault(); if (!action.busy) close(); }}>
    <h2 id="friend-cheer-title">{friend.displayName} 님에게 응원</h2>
    {friend.note && <small>내 메모 · {friend.note}</small>}
    <p id="friend-cheer-scope">친구의 알림함에 도착해요. 알림을 켜 둔 친구에게는 푸시도 가요. 채팅에는 남지 않아요.</p>
    <fieldset className="meeting-plain" disabled={action.busy}>
      <CheerChoices phrase={phrase} say={value => { say(value); action.setError(null); }} />
      {action.error != null && <p className="team-error" role="alert">
        {action.error instanceof TeamApiError && action.error.code === 'IDEMPOTENCY_KEY_REUSED'
          ? '이전 응원과 문구가 달라요. 선택한 문구를 확인하고 다시 보내 주세요.' : teamErrorMessage(action.error)}
      </p>}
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
