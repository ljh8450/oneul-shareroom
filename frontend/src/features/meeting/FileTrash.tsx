import { useCallback, useEffect, useRef, useState } from 'react';
import { TeamApiError } from '../../shared/api/http';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { RequestError } from '../../shared/ui/RequestError';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { fileTrashQuery, getFileTrash, restoreFile } from './catalogApi';
import type { FileTarget, TrashedFile } from './catalogApi';
import { hasErrorStatus, isUncertainWrite } from './meetingApi';

const minute = 60_000;
const hour = 60 * minute;
const day = 24 * hour;

function remaining(ms: number) {
  if (ms <= 0) return '복구 기한 만료';
  if (ms < hour) return Math.ceil(ms / minute) + '분 남음';
  if (ms < day) return Math.ceil(ms / hour) + '시간 남음';
  return Math.ceil(ms / day) + '일 남음';
}

export function FileTrash({ accountId, target, revision, checkSession, onChanged, close }: {
  accountId: string; target: FileTarget; revision: number; checkSession: () => void;
  onChanged: (restored?: TrashedFile) => void; close: () => void;
}) {
  const query = fileTrashQuery(target);
  const read = useCallback(async (cursor: string | null, signal: AbortSignal) => {
    const page = await getFileTrash(query, cursor, signal, accountId);
    // Keep server deadlines accurate even if the local clock is wrong. Never poll for a countdown.
    const offset = Date.now() - Date.parse(page.serverTime);
    return { nextCursor: page.nextCursor, items: page.items.map(file => ({
      ...file, deadline: Date.parse(file.expiresAt) + offset,
    })) };
  }, [query, accountId]);
  const catalog = useCatalog(read, true, checkSession, revision);
  const action = useTeamAction(checkSession);
  const [asking, setAsking] = useState<(TrashedFile & { deadline: number }) | null>(null);
  const [warning, setWarning] = useState('');
  const [now, setNow] = useState(Date.now);
  const alert = useRef<HTMLParagraphElement>(null);
  useEffect(() => {
    const items = catalog.data?.items;
    if (!items?.length) return;
    let timer: number;
    const tick = () => {
      window.clearTimeout(timer);
      const current = Date.now();
      setNow(current);
      const next = items.reduce((soonest, file) => file.deadline > current
        ? Math.min(soonest, file.deadline) : soonest, Infinity);
      if (Number.isFinite(next)) timer = window.setTimeout(tick, Math.min(minute, next - current));
    };
    tick();
    document.addEventListener('visibilitychange', tick);
    return () => {
      window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', tick);
    };
  }, [catalog.data]);
  useEffect(() => {
    if (asking && asking.deadline <= now && !action.busy) {
      setAsking(null);
      setWarning('복구 기한이 지나 이 파일을 복구할 수 없어요.');
    }
  }, [asking, now, action.busy]);
  useEffect(() => {
    if (warning) alert.current?.focus();
  }, [warning]);

  function restore(file: TrashedFile) {
    void action.run(async signal => {
      try {
        await restoreFile(file, accountId, signal);
        if (!signal.aborted) onChanged(file);
      } catch (error) {
        if (signal.aborted) return;
        if (isUncertainWrite(error) || hasErrorStatus(error, 408)) {
          setWarning('복구 결과를 확인하지 못했어요. 휴지통과 파일 목록을 다시 확인해 주세요.');
        } else if (hasErrorStatus(error, 403, 404, 409) && !(error instanceof TeamApiError && error.code === 'CSRF_INVALID')) {
          setWarning('이 파일을 복구할 수 없어요. 복구 기한이 지났거나 파일 상태 또는 권한이 바뀌었어요.');
        } else throw error;
        setAsking(null);
        // No automatic write retry. Reconcile both lists, including open team panels.
        if (target.scope === 'PRIVATE') catalog.reload();
        onChanged();
      }
    });
  }

  const busy = action.busy || catalog.checking || catalog.more.busy;
  return <section className="file-trash" aria-label="파일 휴지통">
    <div className="file-title">
      <button type="button" className="team-text-button" onClick={close}>파일 목록으로</button>
      <button type="button" className="team-text-button" aria-label="휴지통 새로고침" disabled={busy}
        onClick={() => { setWarning(''); catalog.reload(); }}>새로고침</button>
    </div>
    <p className="team-meta">철회 후 30일 안에 모든 버전을 원래 위치로 복구할 수 있어요.</p>
    {warning && <p ref={alert} tabIndex={-1} role="alert" className="team-message team-error">{warning}</p>}
    {catalog.error != null ? <>
      <RequestError error={catalog.error} />
      <button type="button" className="team-secondary" onClick={catalog.reload}>목록 다시 불러오기</button>
    </> : !catalog.data ? <p role="status">휴지통을 불러오는 중이에요.</p> : catalog.data.items.length === 0
      ? <p role="status">복구할 수 있는 파일이 없어요.</p> : <>
        <ul className="meeting-preparations">
          {catalog.data.items.map(file => {
            const left = file.deadline - now;
            return <li key={file.id}>
              <div className="file-details">
                <strong><bdi>{file.name}</bdi></strong>{' '}
                <span className="team-meta file-count">버전 {file.versionCount}개</span>
                <p className="team-meta">철회 <SeoulDate value={file.revokedAt} /></p>
                <p className="team-meta">복구 기한 <SeoulDate value={file.expiresAt} /></p>
              </div>
              <span className={'team-role' + (left < day ? ' file-expiring' : '')}>{remaining(left)}</span>
              <button type="button" className="team-secondary" aria-label={file.name + ' 복구'} disabled={busy || left <= 0}
                onClick={() => { action.setError(null); setWarning(''); setAsking(file); }}>복구</button>
            </li>;
          })}
        </ul>
        {catalog.data.nextCursor && <button type="button" className="team-secondary" disabled={busy}
          onClick={catalog.loadMore}>{catalog.more.busy ? '불러오는 중' : '더 보기'}</button>}
        <RequestError error={catalog.more.error} />
      </>}
    {asking && <ConfirmationDialog title="이 파일을 복구할까요?"
      description={<>
        <strong><bdi>{asking.name}</bdi></strong> · 버전 {asking.versionCount}개<br />
        철회 <SeoulDate value={asking.revokedAt} /><br />
        {target.scope === 'PRIVATE'
          ? '모든 버전을 내 파일로 되돌려요. 나만 볼 수 있어요.'
          : '모든 버전과 기존 회차 연결이 복구돼요. 접근 권한이 있는 팀원이 다시 열고 내려받을 수 있어요.'}
      </>}
      destructive={false} button="복구하기" close={() => setAsking(null)} busy={action.busy}
      error={action.error} confirm={event => { event.preventDefault(); restore(asking); }} />}
  </section>;
}
