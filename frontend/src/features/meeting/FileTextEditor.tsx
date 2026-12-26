import { useId, useMemo, useRef, useState } from 'react';
import { DocumentEditButton } from './DocumentEditButton';
import type { ReactNode } from 'react';
import { useMaterialDialog } from './useMaterialDialog';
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

export type EditorProps = {
  source: FileAsset; target: FileTarget;
  checking: boolean;
  accountId: string; verified: boolean; checkSession: () => void;
  prepare: (file: File, key: string | null) => ReturnType<typeof pendingWrite>;
  onSaved: (file: FileAsset, data: File) => void; onStale: () => void; close: () => void;
};

export default function FileTextEditor({ initial, ...props }: EditorProps & { initial: ReturnType<typeof parseFileText> }) {
  const { source } = props;
  const field = useId();
  const input = useRef<HTMLTextAreaElement>(null);
  const [text, setText] = useState('text' in initial ? initial.text : '');
  const dirty = 'text' in initial && text !== initial.text;
  const file = useMemo(() => 'text' in initial && dirty ? fileRevision(source, initial, text) : null,
    [source, initial, text, dirty]);
  return <RevisionEditor {...props} dirty={dirty} invalid={file ? fileTextProblem(file, text) : ''}
    error={'error' in initial ? initial.error : undefined} build={() => file!}>
    {({ locked, change, invalid }) => 'text' in initial && <>
      <p className="team-meta">v{source.version} · UTF-8{initial.bom ? ' BOM' : ''} · {
        initial.newline === '\r\n' ? 'CRLF' : initial.newline === '\r' ? 'CR' : 'LF'
      } · {((file?.size ?? source.size) / 1024).toLocaleString('ko-KR', { maximumFractionDigits: 1 })} / 256 KiB</p>
      <div className="file-text-label"><label htmlFor={field}>파일 내용</label><span data-field-assist-slot />
        {(!locked || props.checking) && /\.(txt|md)$/i.test(source.name) && <DocumentEditButton
          accountId={props.accountId} checking={props.checking} target={() => {
          const { selectionStart: start, selectionEnd: end } = input.current!;
          const value = text.slice(start, end);
          return {
            fields: value.trim() ? [{ id: 'range', label: '선택한 문구', value, multiline: true }] : [],
            apply(_, replacement) {
              if (input.current?.value !== text) return;
              change(); setText(text.slice(0, start) + replacement + text.slice(end));
            },
          };
        }} />}
      </div>
      <textarea id={field} ref={input} value={text} readOnly={locked}
        aria-invalid={!!invalid} autoCorrect="off" autoCapitalize="off" spellCheck={false} autoComplete="off"
        onChange={event => { setText(event.target.value); change(); }} />
    </>}
  </RevisionEditor>;
}

export function RevisionEditor({ source, target, accountId, verified, dirty, invalid, error, build, children, office, onEdit,
  checkSession, prepare, onSaved, onStale, close }: EditorProps & {
    office?: boolean; dirty: boolean; invalid?: string; error?: string; build: () => File | Promise<File>;
    onEdit?: () => void;
    children: (state: { locked: boolean; invalid?: string; change: () => void }) => ReactNode;
  }) {
  const title = useId();
  const action = useTeamAction(checkSession);
  const [asking, setAsking] = useState<'discard' | 'save' | null>(null);
  const [blocked, setBlocked] = useState('');
  const [retry, setRetry] = useState<string | null>(null);
  const [prepared, setPrepared] = useState<File | null>(null);
  const [problem, setProblem] = useState('');
  const ready = !onEdit && dirty && verified && !action.busy && !invalid && !blocked && !problem;
  function change() { setPrepared(null); setProblem(''); action.setError(null); }

  async function prepareFile() {
    if (prepared) return prepared;
    try {
      const file = await build();
      setPrepared(file);
      return file;
    } catch (failure) {
      setProblem(failure instanceof Error ? failure.message : '수정본을 만들지 못했어요.');
    }
  }

  const dialog = useMaterialDialog(dirty);

  function requestClose() {
    if (action.busy) return;
    if (dirty) setAsking('discard');
    else close();
  }

  function save() {
    setAsking(null);
    if (!ready) return;
    void action.run(async signal => {
      const file = await prepareFile();
      if (!file || signal.aborted) return;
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

  return <dialog className={'team-dialog file-text-editor' + (office ? ' office-editor' : '')} aria-labelledby={title} ref={dialog}
    data-no-ai={office || undefined}
    onCancel={event => {
      if (event.currentTarget !== event.target) return;
      event.preventDefault();
      requestClose();
    }}>
    <h2 id={title}>{source.name} {onEdit ? '내용 보기' : '웹에서 수정'}</h2>
    {error ? <p className="team-message team-error" role="alert">
      {error} {onEdit ? '파일을 내려받아 원래 앱에서 확인해 주세요.' : '파일을 내려받아 수정한 뒤 새 버전으로 올릴 수 있어요.'}
    </p> : <>
      {children({ locked: action.busy || !verified || !!retry || !!blocked, change, invalid })}
      {(invalid || problem) && <p role="alert" className="team-message team-error">{invalid || problem}</p>}
      {blocked ? <p role="alert" className="team-message team-error">{blocked}</p>
        : onEdit ? null
        : !verified ? <p role="status">최신 버전과 수정 권한을 확인해야 저장할 수 있어요.</p>
        : retry ? <p role="alert">저장 결과를 확인하지 못했어요. 같은 수정본으로 다시 저장하거나 내려받아 보관하세요.</p>
        : office ? null : <p className="team-meta">{dirty ? '아직 저장하지 않은 수정본이에요.' : '내용을 바꾸면 새 버전으로 저장할 수 있어요.'}</p>}
      <RequestError error={action.error} />
    </>}
    <div className="team-actions">
      {!error && onEdit && verified && <button type="button" className="team-primary" onClick={onEdit}>수정으로 전환</button>}
      {!error && !onEdit && <>
        <button type="button" className="team-primary" disabled={!ready}
          onClick={() => retry ? save() : setAsking('save')}>
          {action.busy ? '저장 중' : retry ? '다시 저장' : '새 버전으로 저장'}
        </button>
        <button type="button" className="team-secondary" disabled={!dirty || action.busy || !!problem}
          onClick={() => void action.run(async signal => {
            const file = await prepareFile();
            if (file && !signal.aborted) downloadText(file);
          })}>수정본 내려받기</button>
      </>}
      <button type="button" className="team-secondary" disabled={action.busy} onClick={requestClose}>닫기</button>
    </div>
    {asking === 'discard' && <ConfirmationDialog title="수정본을 닫을까요?"
      description="이 화면의 변경 내용이 사라져요. 필요하면 돌아가서 수정본을 먼저 내려받으세요."
      button="저장하지 않고 닫기" close={() => setAsking(null)} busy={false} error={null}
      confirm={event => { event.preventDefault(); close(); }} />}
    {asking === 'save' && <ConfirmationDialog title={'v' + (source.version + 1) + '로 저장할까요?'}
      description={<>{!verified ? '최신 버전과 수정 권한을 다시 확인해 주세요.' : source.scope === 'PRIVATE'
        ? '내 파일에 새 버전을 추가해요. 이전 버전도 남아요.'
        : '팀원 모두가 새 버전을 볼 수 있어요. 기존 회차에 첨부된 버전은 그대로예요.'}
        {office && verified && ' 저장할 때만 수정한 문서 전체를 한 번 전송해요.'}</>}
      button={verified ? '저장 확인' : '확인'} close={() => setAsking(null)} busy={false} error={null}
      destructive={false} confirm={event => { event.preventDefault(); save(); }} />}
  </dialog>;
}
