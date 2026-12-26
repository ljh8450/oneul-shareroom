import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import type { pendingWrite } from '../../shared/api/pendingWrite';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { RequestError } from '../../shared/ui/RequestError';
import { uploadFile } from './catalogApi';
import type { FileAsset, FileTarget } from './catalogApi';
import { hasErrorStatus, isUncertainWrite } from './meetingApi';
import { downloadText } from './TemplateWorkText';
import { fileRevision, fileTextProblem } from './fileText';
import type { parseFileText } from './fileText';
import './FileTextEditor.css';

type Props = {
  source: FileAsset; initial: ReturnType<typeof parseFileText>; target: FileTarget;
  accountId: string; verified: boolean; checkSession: () => void;
  prepare: (file: File, key: string | null) => ReturnType<typeof pendingWrite>;
  onSaved: (file: FileAsset, data: File) => void; onStale: () => void; close: () => void;
};

export default function FileTextEditor({ source, initial, target, accountId, verified,
  checkSession, prepare, onSaved, onStale, close }: Props) {
  const dialog = useRef<HTMLDialogElement>(null);
  const title = useId();
  const field = useId();
  const action = useTeamAction(checkSession);
  const [text, setText] = useState('text' in initial ? initial.text : '');
  const [asking, setAsking] = useState<'discard' | 'save' | null>(null);
  const [blocked, setBlocked] = useState('');
  const [retry, setRetry] = useState<string | null>(null);
  const dirty = 'text' in initial && text !== initial.text;
  const file = useMemo(() => 'text' in initial && dirty ? fileRevision(source, initial, text) : null,
    [source, initial, text, dirty]);
  const invalid = file ? fileTextProblem(file, text) : '';
  const ready = file && verified && !action.busy && !invalid && !blocked;

  useEffect(() => {
    const element = dialog.current;
    const origin = document.activeElement;
    const viewport = window.visualViewport;
    function fitKeyboard() {
      if (!viewport || !element) return;
      element.style.setProperty('--editor-viewport', viewport.height + 'px');
      element.style.setProperty('--editor-offset', viewport.offsetTop + 'px');
    }
    fitKeyboard();
    viewport?.addEventListener('resize', fitKeyboard);
    viewport?.addEventListener('scroll', fitKeyboard);
    element?.showModal();
    return () => {
      viewport?.removeEventListener('resize', fitKeyboard);
      viewport?.removeEventListener('scroll', fitKeyboard);
      element?.close();
      if (origin instanceof HTMLElement && origin.isConnected) origin.focus();
    };
  }, []);

  useEffect(() => {
    if (!dirty) return;
    function warn(event: BeforeUnloadEvent) {
      event.preventDefault();
      event.returnValue = true;
    }
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);

  function requestClose() {
    if (action.busy) return;
    if (dirty) setAsking('discard');
    else close();
  }

  function save() {
    setAsking(null);
    if (!ready || !file) return;
    void action.run(async signal => {
      const intent = await prepare(file, retry);
      if (signal.aborted) return;
      try {
        const saved = await uploadFile(file, target, source.kind, source.id, accountId, intent.key, signal);
        intent.complete();
        if (!signal.aborted) onSaved(saved.file, file);
      } catch (error) {
        if (signal.aborted) return;
        if (isUncertainWrite(error) || hasErrorStatus(error, 408)) {
          // Retry only on explicit request with the exact same file and key.
          setRetry(intent.key);
          return;
        }
        intent.complete();
        setRetry(null);
        if (hasErrorStatus(error, 403, 404, 409)) {
          setBlocked(hasErrorStatus(error, 409)
            ? '최신 버전이나 업무 상태가 바뀌었어요. 수정본을 내려받고 목록을 다시 확인해 주세요.'
            : '파일이 철회되었거나 수정 권한이 바뀌었어요. 이 화면에서는 저장할 수 없어요.');
          onStale();
          return;
        }
        throw error;
      }
    });
  }

  return <dialog className="team-dialog file-text-editor" aria-labelledby={title} ref={dialog}
    onCancel={event => {
      if (event.currentTarget !== event.target) return;
      event.preventDefault();
      requestClose();
    }}>
    <h2 id={title}>{source.name} 웹에서 수정</h2>
    {'error' in initial ? <p className="team-message team-error" role="alert">
      {initial.error} 파일을 내려받아 수정한 뒤 새 버전으로 올릴 수 있어요.
    </p> : <>
      <p className="team-meta">v{source.version} · UTF-8{initial.bom ? ' BOM' : ''} · {
        initial.newline === '\r\n' ? 'CRLF' : initial.newline === '\r' ? 'CR' : 'LF'
      } · {((file?.size ?? source.size) / 1024).toLocaleString('ko-KR', { maximumFractionDigits: 1 })} / 256 KiB</p>
      <label htmlFor={field}>파일 내용</label>
      <textarea id={field} value={text} readOnly={action.busy || !verified || !!retry || !!blocked}
        aria-invalid={!!invalid} autoCorrect="off" autoCapitalize="off" spellCheck={false} autoComplete="off"
        onChange={event => { setText(event.target.value); action.setError(null); }} />
      {invalid && <p role="alert" className="team-message team-error">{invalid}</p>}
      {blocked ? <p role="alert" className="team-message team-error">{blocked}</p>
        : !verified ? <p role="status">최신 버전과 수정 권한을 확인해야 저장할 수 있어요.</p>
        : retry ? <p role="alert">저장 결과를 확인하지 못했어요. 같은 수정본으로 다시 저장하거나 내려받아 보관하세요.</p>
        : <p className="team-meta">{dirty ? '아직 저장하지 않은 수정본이에요.' : '내용을 바꾸면 새 버전으로 저장할 수 있어요.'}</p>}
      <RequestError error={action.error} />
    </>}
    <div className="team-actions">
      {'text' in initial && <>
        <button type="button" className="team-primary" disabled={!ready}
          onClick={() => retry ? save() : setAsking('save')}>
          {action.busy ? '저장 중' : retry ? '다시 저장' : '새 버전으로 저장'}
        </button>
        <button type="button" className="team-secondary" disabled={!file}
          onClick={() => file && downloadText(file)}>수정본 내려받기</button>
      </>}
      <button type="button" className="team-secondary" disabled={action.busy} onClick={requestClose}>닫기</button>
    </div>
    {asking === 'discard' && <ConfirmationDialog title="수정본을 닫을까요?"
      description="이 화면의 변경 내용이 사라져요. 필요하면 돌아가서 수정본을 먼저 내려받으세요."
      button="저장하지 않고 닫기" close={() => setAsking(null)} busy={false} error={null}
      confirm={event => { event.preventDefault(); close(); }} />}
    {asking === 'save' && <ConfirmationDialog title={'v' + (source.version + 1) + '로 저장할까요?'}
      description={!verified ? '최신 버전과 수정 권한을 다시 확인해 주세요.' : source.scope === 'PRIVATE'
        ? '내 파일에 새 버전을 추가해요. 이전 버전도 남아요.'
        : '팀원 모두가 새 버전을 볼 수 있어요. 기존 회차에 첨부된 버전은 그대로예요.'}
      button={verified ? '저장 확인' : '확인'} close={() => setAsking(null)} busy={false} error={null}
      destructive={false} confirm={event => { event.preventDefault(); save(); }} />}
  </dialog>;
}
