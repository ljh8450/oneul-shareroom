import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { TeamApiError } from '../../shared/api/http';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { RequestError } from '../../shared/ui/RequestError';
import { notifyTeamFileChanged } from './AttachmentPanel';
import { uploadFile } from './catalogApi';
import type { FileTarget, TemplateVersion } from './catalogApi';
import { isUncertainWrite } from './meetingApi';
import { fileTextProblem } from './fileText';
import TextImport from './TemplateWorkImport';
import { downloadText, templateFile } from './TemplateWorkText';
import type { TextFormat } from './TemplateWorkText';
import './TemplateWork.css';

type Props = {
  version: TemplateVersion; teamId: string; meetingId?: string; canUpload?: boolean;
  accountId: string; verified: boolean; checkSession: () => void; close: () => void;
};

export default function TemplateWork({ version, teamId, meetingId, canUpload, accountId, verified, checkSession, close }: Props) {
  const dialog = useRef<HTMLDialogElement>(null);
  const title = useId();
  const filenameId = useId();
  const formatId = useId();
  const bodyId = useId();
  const initialName = Array.from(version.title).slice(0, 55).join('') + ' 작성본';
  const [name, setName] = useState(initialName);
  const [format, setFormat] = useState<TextFormat>('txt');
  const [body, setBody] = useState(version.body);
  const [downloaded, setDownloaded] = useState(false);
  const [importing, setImporting] = useState(false);
  const [discard, setDiscard] = useState(false);
  const [blockedMeeting, setBlockedMeeting] = useState(false);
  const [saved, setSaved] = useState('');
  const action = useTeamAction(checkSession);
  const pending = useRef<{ scope: string; key: string } | null>(null);
  const file = useMemo(() => templateFile(name, body, format), [name, body, format]);
  const destination = canUpload && !blockedMeeting ? meetingId : undefined;
  const dirty = !saved && !downloaded && (name !== initialName || body !== version.body || format !== 'txt');
  const invalid = !name.trim() ? '작성본 파일 이름을 입력해 주세요.'
    : !body.trim() ? '작성본 본문을 입력해 주세요.'
    : fileTextProblem(file, body);

  useEffect(() => {
    const node = dialog.current;
    const trigger = document.activeElement;
    node?.showModal();
    return () => {
      node?.close();
      if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus();
    };
  }, []);

  useEffect(() => {
    if (!dirty) return;
    const warn = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);

  function change() {
    pending.current = null;
    action.setError(null);
    setDownloaded(false);
  }

  function finish() {
    if (!action.busy) {
      if (dirty) setDiscard(true);
      else close();
    }
  }

  function share() {
    if (!verified || action.busy || importing || saved || invalid) return;
    const target: FileTarget = destination ? { scope: 'MEETING', meetingId: destination } : { scope: 'TEAM', teamId };
    void action.run(async signal => {
      // Same identity as a normal upload of the downloaded file. Never retry a write automatically.
      const scope = JSON.stringify([destination ?? target, null, 'ATTACHMENT']);
      const key = pending.current?.scope === scope ? pending.current.key : crypto.randomUUID();
      const intent = await pendingWrite(accountId, 'files', scope, key, file);
      if (signal.aborted) return;
      pending.current = { scope, key: intent.key };
      try {
        const result = await uploadFile(file, target, 'ATTACHMENT', null, accountId, intent.key, signal);
        intent.complete();
        if (signal.aborted) return;
        pending.current = null;
        setSaved(destination ? '회차에 첨부했어요. 회차 첨부와 팀 파일에서 다시 볼 수 있어요.'
          : '팀 파일에 저장했어요. 팀 파일에서 이 작성본을 열어 수정할 수 있어요.');
        notifyTeamFileChanged(teamId, result.file, file);
      } catch (error) {
        if (!signal.aborted && destination && error instanceof TeamApiError &&
            ['FORBIDDEN', 'NOT_FOUND', 'INVALID_MEETING_STATE'].includes(error.code)) {
          intent.complete();
          pending.current = null;
          setBlockedMeeting(true);
        }
        throw error;
      }
    });
  }

  return <dialog className="team-dialog template-work" ref={dialog} aria-labelledby={title}
    onCancel={event => { event.preventDefault(); finish(); }}>
    <div className="template-work-heading">
      <h2 id={title}>양식으로 작성</h2>
      <button type="button" className="team-text-button" disabled={action.busy} onClick={finish}>닫기</button>
    </div>
    <p className="team-meta">{version.title} · v{version.number}</p>
    {saved ? <p className="team-message" role="status">{saved}</p> : <>
      <p className="team-meta">원본은 그대로 남아요. 작성본은 자동으로 저장되지 않아요.</p>
      <fieldset className="meeting-plain meeting-fields" disabled={action.busy}>
        <div className="template-work-name">
          <div className="meeting-field">
            <label htmlFor={filenameId}>작성본 파일 이름</label>
            <input id={filenameId} maxLength={60} value={name} onChange={event => { change(); setName(event.target.value); }} />
          </div>
          <div className="meeting-field">
            <label htmlFor={formatId}>파일 형식</label>
            <select id={formatId} value={format} onChange={event => { change(); setFormat(event.target.value as TextFormat); }}>
              <option value="txt">TXT</option>
              <option value="md">MD</option>
            </select>
          </div>
        </div>
        <div className="meeting-field">
          <label htmlFor={bodyId}>작성본 본문</label>
          <textarea id={bodyId} rows={8} readOnly={importing} value={body} onChange={event => { change(); setBody(event.target.value); }} />
        </div>
        <TextImport body={body} onPending={setImporting} apply={(text, kind) => { change(); setBody(text); setFormat(kind); }} />
      </fieldset>
      {invalid && <p className="team-message team-error" role="alert">{invalid}</p>}
      <RequestError error={action.error} />
      {action.error != null && isUncertainWrite(action.error) &&
        <p className="team-meta">저장 결과를 확인하지 못했어요. 같은 내용으로 다시 시도하거나 작성본을 내려받아 보관하세요.</p>}
      {meetingId && !destination &&
        <p className="team-meta">이 회차에는 첨부할 수 없어요. 팀 파일로 따로 공유할 수 있어요.</p>}
    </>}
    <p className="team-meta">{file.name} · {file.size < 1024 ? file.size + ' B' : (file.size / 1024).toFixed(1) + ' KiB'}
      {!saved && ' / 최대 256 KiB'}</p>
    <div className="team-actions">
      <button type="button" className="team-secondary" disabled={importing || !name.trim() || !body.trim()}
        onClick={() => { downloadText(file); setDownloaded(true); }}>작성본 내려받기</button>
      <button type="button" className="team-text-button" disabled={!verified} onClick={() =>
        downloadText(templateFile(version.title + ' v' + version.number, version.body, format))}>원본 내려받기</button>
    </div>
    {!saved && <div className="template-work-share">
      <p className="team-meta">공유하면 팀원 모두가 작성본을 볼 수 있어요.</p>
      <button type="button" className="team-primary" disabled={!verified || action.busy || importing || !!invalid} onClick={share}>
        {action.busy ? '저장 중' : destination ? '이 회차에 첨부' : '팀 파일로 공유'}
      </button>
    </div>}
    {discard && <ConfirmationDialog title="작성본을 닫을까요?"
      description="작성 중인 내용이 사라져요. 기기에 보관하려면 돌아가서 작성본을 내려받으세요."
      button="저장하지 않고 닫기" close={() => setDiscard(false)} busy={false} error={null}
      confirm={event => { event.preventDefault(); close(); }} />}
  </dialog>;
}
