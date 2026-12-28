import { useEffect, useRef, useState } from 'react';
import { TeamApiError, teamErrorMessage, write } from '../../shared/api/http';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { withTimeout } from '../../shared/api/session';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { StudyAvatar, StudyIcon } from './StudyArt';
import type { ShareMode, StudyBoard, StudySharing } from './types';

export const modes = {
  PRIVATE: '나만 보기', STATUS: '상태만', TIME: '시간만', BOTH: '상태와 시간',
};
const preview = {
  PRIVATE: '친구에게 보이던 상태와 시간이 모두 숨겨져요. 내 기록은 그대로 남아요.',
  STATUS: '집중 중인지 쉬고 있는지만 보여요. 공부 시간은 숨겨요.',
  TIME: '마친 공부의 오늘 누적과 최근 7일 합계가 보여요. 현재 상태는 숨겨요.',
  BOTH: '지금 상태와 이번 집중 시간, 진행 중인 시간을 포함한 오늘 누적과 최근 7일 기록이 보여요.',
};

function same(a: StudySharing, b: StudySharing) {
  const ids = new Set(a.friendIds);
  return a.mode === b.mode && ids.size === b.friendIds.length && b.friendIds.every(id => ids.has(id));
}

export function StudySharingDialog({ board, accountId, checkSession, close, saved, reload }: {
  board: StudyBoard; accountId: string; checkSession: () => void;
  close: () => void; saved: (board: StudyBoard) => void; reload: () => void;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  const action = useTeamAction(checkSession);
  const [initial] = useState(board.sharing);
  const [mode, setMode] = useState(initial.mode);
  const [selection, setSelection] = useState(initial.friendIds);
  const [search, setSearch] = useState('');
  const pending = useRef<{ body: string; key: string } | null>(null);
  const ids = new Set(selection);
  const recipients = board.friends.filter(friend => ids.has(friend.id));
  const isPrivate = mode === 'PRIVATE';
  const change: StudySharing = { mode, friendIds: isPrivate ? [] : recipients.map(friend => friend.id) };
  const changedElsewhere = !same(initial, board.sharing) || (!isPrivate && recipients.length !== ids.size);
  const term = search.trim().toLocaleLowerCase();
  const list = board.friends.filter(f => !term || [f.displayName, f.note].some(s => s?.toLocaleLowerCase().includes(term)));
  const saveAllowed = !action.busy && !changedElsewhere && (isPrivate || recipients.length > 0) && !same(initial, change);
  useEffect(() => {
    const dialog = ref.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);

  function apply() {
    if (!saveAllowed) return;
    void action.run(async signal => {
      const path = '/api/study/sharing';
      const body = JSON.stringify({ ...change, expected: initial });
      const key = pending.current?.body === body ? pending.current.key : crypto.randomUUID();
      const intent = await pendingWrite(accountId, path, body, key);
      pending.current = { body, key: intent.key };
      try {
        const next = await withTimeout(signal, 20000, async child => {
          const response = await write(path, accountId, child, {
            method: 'PUT', headers: { 'Idempotency-Key': intent.key }, body,
          });
          return await response.json() as StudyBoard;
        });
        if (signal.aborted) return;
        intent.complete();
        pending.current = null;
        if (!same(next.sharing, change)) { reload(); return; }
        saved(next);
      } catch (error) {
        if (error instanceof TeamApiError && [400, 403, 404, 409].includes(error.status)) {
          intent.complete();
          pending.current = null;
          if ([404, 409].includes(error.status)) { reload(); return; }
        }
        throw error;
      }
    });
  }

  function dismiss() {
    if (action.busy) return;
    if (pending.current) reload();
    else close();
  }
  return <dialog className="team-dialog study-dialog" ref={ref} aria-labelledby="study-sharing-title"
    onCancel={e => { e.preventDefault(); dismiss(); }}>
    <div className="study-dialog-top">
      <h2 id="study-sharing-title">내 공부 공유 설정</h2>
      <button type="button" aria-label="닫기" disabled={action.busy} onClick={dismiss}><StudyIcon name="close" size={21}/></button>
    </div>
    <div className="study-dialog-body">
      <div className="study-modes" role="group" aria-label="공유할 정보">
        {(Object.keys(modes) as ShareMode[]).map(value =>
          <button key={value} type="button" aria-pressed={mode === value} disabled={action.busy}
            onClick={() => { setMode(value); action.setError(null); }}>
            <StudyIcon name={value === 'PRIVATE' ? 'lock' : value === 'TIME' ? 'time' : value === 'BOTH' ? 'people' : 'active'}/>
            {modes[value]}
          </button>)}
      </div>
      <p className="study-permission-info">{preview[mode]}</p>
      {!isPrivate && <>
        <div className="study-line">
          <h3>공유할 친구 <b>{recipients.length}명</b></h3>
          {recipients.length > 0 && <button type="button" className="study-clear" disabled={action.busy}
            onClick={() => setSelection([])}>선택 해제</button>}
        </div>
        {board.friends.length > 8 && <input type="search" value={search} disabled={action.busy}
          aria-label="친구 찾기" placeholder="이름 또는 내 메모로 찾기" onChange={e => setSearch(e.target.value)} />}
        <div className="study-choices" data-long={board.friends.length > 8 || board.friends.some(f => f.displayName.length > 7)}
          role="group" aria-label="공유 대상 선택">
          {list.map(f => {
            const picked = ids.has(f.id);
            return <button type="button" key={f.id} disabled={action.busy} aria-pressed={picked}
              aria-label={f.displayName + ' 공유 대상' + (f.note ? ' · 내 메모 ' + f.note : '')}
              onClick={() => {
                setSelection(picked ? selection.filter(id => id !== f.id) : [...selection, f.id]);
                action.setError(null);
              }}>
              <span className="study-portrait"><StudyAvatar id={f.id}/>
                {picked && <i><StudyIcon name="check" size={13}/></i>}</span>
              <span>{f.displayName}</span>
              {f.note && <small>{f.note}</small>}
            </button>;
          })}
        </div>
        {!list.length && <p>{board.friends.length ? '일치하는 친구가 없어요.' : '친구 요청을 수락한 뒤 공유할 수 있어요.'}</p>}
      </>}
    </div>
    <div className="study-dialog-bottom">
      {changedElsewhere ? <p role="alert">공개 설정이나 친구 목록이 변경됐어요. 닫고 다시 확인해 주세요.</p>
        : !isPrivate && <div className="study-preview" aria-live="polite">
          <strong>{recipients.length ? recipients.map(f => f.displayName).join(', ') + ' · ' + modes[mode] : '공유할 친구를 골라 주세요'}</strong>
          {(mode === 'TIME' || mode === 'BOTH') && <small>서로 시간을 공유하면 그때부터 겹친 집중 시간도 보여요.</small>}
          <small>공유 전 기록과 할 일 제목, 내 메모는 보이지 않아요.</small>
        </div>}
      {action.error != null && <p className="team-error" role="alert">{teamErrorMessage(action.error)}</p>}
      <div className="study-dialog-actions">
        <button type="button" className="team-secondary" disabled={action.busy} onClick={dismiss}>취소</button>
        <button type="button" className="team-primary" disabled={!saveAllowed} onClick={apply}>
          {action.busy ? '적용 중…' : action.error ? '다시 시도' : '설정 적용'}</button>
      </div>
    </div>
  </dialog>;
}
