import { useCallback, useEffect, useEffectEvent, useId, useRef, useState } from 'react';
import type { ComponentType, RefObject } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { fileContent, getAttachments, getLatestTeamFiles, getTaskFiles, revokeFile, selectFile, uploadFile } from './catalogApi';
import type { FileAsset, FileKind, FileTarget, TaskTarget } from './catalogApi';
import type { EditorProps } from './FileTextEditor';
import { revisionAccess } from './revisionAccess';
import type { useFileEntry } from './useFileEntry';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { hasErrorStatus, isUncertainWrite } from './meetingApi';
import { TeamApiError } from '../../shared/api/http';
import { useFileSeed, useTeamFile } from '../../shared/api/useTeamFile';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { meetingPath } from '../../teamEntry';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { FileTrash } from './FileTrash';

const maxBytes = 10 * 1024 * 1024;
const fileSize = new Intl.NumberFormat('ko-KR', { maximumFractionDigits: 1 });
type FileEdit = { Editor: ComponentType<EditorProps> };
const officeLimit = 3 * 1024 * 1024;

async function loadEditor(name: string, bytes: Blob, preview: boolean): Promise<FileEdit> {
  const office = officeName.test(name);
  if (office) {
    const { openOffice, default: OfficeEditor } = await import('./office/OfficeEditor');
    const initial = await openOffice(name, bytes);
    return { Editor: props => <OfficeEditor {...props} initial={initial} preview={preview} /> };
  }
  const [{ default: FileTextEditor }, { parseFileText }] = await Promise.all([
    import('./FileTextEditor'), import('./fileText'),
  ]);
  const initial = parseFileText(await bytes.arrayBuffer());
  return { Editor: props => <FileTextEditor {...props} initial={initial} /> };
}

export function FileDownload({ id, name, label = name, verified, checkSession, openEditor, remember, seed, preview = false }: {
  id: string; name: string; label?: string; verified: boolean; checkSession: () => void;
  openEditor?: (edit: FileEdit) => void; remember?: (data: Blob) => void; seed?: ReturnType<typeof useFileSeed>;
  preview?: boolean;
}) {
  const action = useTeamAction(checkSession);
  const readFile = useTeamFile(fileContent(id), seed);
  const [opening, setOpening] = useState(false);
  const openLabel = preview ? '내용 보기' : '웹에서 수정';
  return <>
    <button className="team-text-button" type="button" aria-label={label + ' 내려받기'} disabled={!verified || action.busy}
      onClick={() => void action.run(async signal => {
        setOpening(false);
        const data = await readFile(signal);
        if (signal.aborted) return;
        remember?.(data);
        const url = URL.createObjectURL(data);
        const download = document.createElement('a');
        download.href = url;
        download.download = name;
        download.click();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
      })}>{action.busy && !opening ? '불러오는 중' : '내려받기'}</button>
    {openEditor && <button type="button" className="team-text-button" aria-label={label + ' ' + openLabel}
      disabled={!verified || action.busy} onClick={() => void action.run(async signal => {
        setOpening(true);
        // Explicit clicks only. Share this row's revalidating reader with downloads.
        const data = await readFile(signal);
        if (signal.aborted) return;
        const editor = await loadEditor(name, data, preview);
        if (signal.aborted) return;
        remember?.(data);
        openEditor(editor);
      })}>{action.busy && opening ? '열기 중' : openLabel}</button>}
    <RequestError error={action.error} />
  </>;
}

type AttachmentContext =
  | { kind: 'personal' }
  | { kind: 'team'; teamId: string }
  | { kind: 'task'; teamId: string; target: TaskTarget }
  | { kind: 'meeting'; teamId: string; meetingId: string; canUpload: boolean; canSelect: boolean };

// The team catalog and open task panels can show the same file on the same page.
const changes = new EventTarget();

type FileChange = { file: FileAsset | null; hash?: ReturnType<typeof digest> };

export function notifyTeamFileChanged(teamId: string, file: FileAsset, local?: File) {
  const detail: FileChange = { file, hash: local && digest(local) };
  changes.dispatchEvent(new CustomEvent(teamId, { detail }));
}

function canRevise(file: FileAsset) {
  return file.canManage && file.canRevise !== false && file.latest;
}

const officeName = /\.(docx|xlsx|pptx|hwp|hwpx)$/i;
const smallScreen = matchMedia('(max-width: 640px), (max-width: 1024px) and (pointer: coarse)');
const classic = /\.(doc|xls|ppt)$/i;

function textFile(file: FileAsset) {
  return file.kind === 'ATTACHMENT' && /\.(txt|md|csv|json)$/i.test(file.name) &&
    ['text/plain', 'text/markdown', 'text/csv', 'application/json'].includes(file.contentType);
}

// Keep one digest in this panel only. A cache miss never downloads a file just to compare it.
async function digest(data: Blob) {
  try {
    return new Uint8Array(await crypto.subtle.digest('SHA-256', await data.arrayBuffer()));
  } catch { return null; }
}

type LastFile = { accountId: string; id: string; version: number; digest: ReturnType<typeof digest> };

function uploadIntent(accountId: string, target: FileTarget, kind: FileKind, source: FileAsset | null,
    file: File, key: string | null, reuse = false) {
  // Preserve the existing private and ordinary meeting retry keys across both editing paths.
  const destination = target.scope === 'PRIVATE' ? null
    : target.scope === 'MEETING' && !target.preparationId ? target.meetingId : target;
  const scope = JSON.stringify([destination, source?.id, kind, ...(reuse ? ['reusePrivate'] : [])]);
  return pendingWrite(accountId, 'files', scope, key ?? crypto.randomUUID(), file);
}

export function TaskFiles({ title, teamId, target, accountId, verified, pageChecking, checkSession }: {
  pageChecking?: boolean;
  title: string; teamId: string; target: TaskTarget; accountId: string; verified: boolean; checkSession: () => void;
}) {
  const [open, setOpen] = useState(false);
  const panel = useId();
  return <div className="task-files">
    <button type="button" className="team-text-button task-files-toggle" aria-label={title + ' 업무 파일'}
      aria-expanded={open} aria-controls={panel} disabled={!verified} onClick={() => setOpen(value => !value)}>
      <MobileIcon name="paperclip" /> 업무 파일 <MobileIcon name="right" />
    </button>
    <div id={panel} hidden={!open}>
      {open && <AttachmentPanel context={{ kind: 'task', teamId, target }} accountId={accountId}
        verified={verified} pageChecking={pageChecking} checkSession={checkSession} />}
    </div>
  </div>;
}

function uploadTarget(context: AttachmentContext, source: FileAsset | null): FileTarget {
  // A version belongs to its original destination even when edited in a different meeting.
  if (context.kind === 'personal') return { scope: 'PRIVATE' };
  if (source) {
    if (source.scope === 'TEAM') return { scope: 'TEAM', teamId: context.teamId,
      ...(source.goalId && { goalId: source.goalId }) };
    if (source.scope === 'MEETING' && source.meetingId) return { scope: 'MEETING', meetingId: source.meetingId,
      ...(source.preparationId && { preparationId: source.preparationId }) };
    throw new Error('파일의 원본 위치를 확인할 수 없어요.');
  }
  if (context.kind === 'team') return { scope: 'TEAM', teamId: context.teamId };
  if (context.kind === 'meeting') return { scope: 'MEETING', meetingId: context.meetingId };
  return 'goalId' in context.target ? { scope: 'TEAM', ...context.target } : { scope: 'MEETING', ...context.target };
}

export function AttachmentPanel({ revision = 0, context, accountId, verified, pageChecking = false, checkSession, fileEntry }: {
  pageChecking?: boolean;
  fileEntry?: ReturnType<typeof useFileEntry>;
  revision?: number; context: AttachmentContext; accountId: string; verified: boolean; checkSession: () => void;
}) {
  const teamId = context.kind === 'personal' ? null : context.teamId;
  const task = context.kind === 'task' ? context.target : null;
  const meetingId = context.kind === 'meeting' ? context.meetingId : task && 'meetingId' in task ? task.meetingId : null;
  const preparationId = task && 'preparationId' in task ? task.preparationId : null;
  const goalId = task && 'goalId' in task ? task.goalId : null;
  const library = context.kind === 'team';
  const location = JSON.stringify([accountId, teamId, meetingId, preparationId, goalId]);
  const heading = useId();
  const trashId = useId();
  const trashToggle = useRef<HTMLButtonElement>(null);
  const [trashLocation, setTrashLocation] = useState<string | null>(null);
  const [trashRevision, setTrashRevision] = useState(0);
  const trashOpen = trashLocation === location;
  const action = useTeamAction(checkSession);
  const [editing, setEditing] = useState<{ source: FileAsset | null } | null>(null);
  const [editFile, setEditFile] = useState<(FileEdit & { source: FileAsset; location: string }) | null>(null);
  const seed = useFileSeed(location);
  const [compact, setCompact] = useState(smallScreen.matches);
  useEffect(() => {
    const refreshSize = () => setCompact(smallScreen.matches);
    smallScreen.addEventListener('change', refreshSize);
    return () => smallScreen.removeEventListener('change', refreshSize);
  }, []);
  const last = useRef<LastFile | null>(null);
  const [asking, setAsking] = useState<FileAsset | null>(null);
  const [choosing, setChoosing] = useState(false);
  const [notice, setNotice] = useState('');
  const read = useCallback((cursor: string | null, signal: AbortSignal) => {
    if (preparationId && meetingId) return getTaskFiles({ meetingId, preparationId }, cursor, signal, accountId);
    if (goalId && teamId) return getTaskFiles({ teamId, goalId }, cursor, signal, accountId);
    if (library && teamId) return getLatestTeamFiles(teamId, cursor, signal);
    if (!cursor && fileEntry) return fileEntry.read('attachments', signal);
    return getAttachments(meetingId, cursor, signal, accountId);
  }, [library, teamId, meetingId, preparationId, goalId, accountId, fileEntry]);
  const local = useCatalog(read, true, checkSession, revision);
  const catalog = fileEntry ? { ...local, reload: fileEntry.reload } : local;
  const enabled = verified && !catalog.checking && !action.busy;
  const canUpload = context.kind === 'task'
    ? catalog.data && 'canUpload' in catalog.data && catalog.data.canUpload === true
    : context.kind !== 'meeting' || context.canUpload;
  const refresh = useEffectEvent(({ file, hash }: FileChange) => {
    // A restore can bring back links to several meetings. The trash list has no linked IDs.
    if (!hash && trashOpen) setTrashRevision(value => value + 1);
    if (!file) {
      catalog.reload();
      return;
    }
    // Linked versions in a different meeting stay pinned, but may lose revision rights.
    if (context.kind === 'meeting' && meetingId !== file.meetingId && catalog.data &&
        !catalog.data.items.some(item => item.rootFileId === file.rootFileId)) return;
    if (hash) last.current = { accountId, id: file.id, version: file.version, digest: hash };
    else if (last.current?.id === file.id) last.current = null;
    catalog.reload();
  });
  useEffect(() => {
    if (!teamId) return;
    const listener = (event: Event) => {
      const change = (event as CustomEvent<FileChange>).detail;
      const { file } = change;
      if (file && (preparationId && preparationId !== file.preparationId || goalId && goalId !== file.goalId)) return;
      refresh(change);
    };
    changes.addEventListener(teamId, listener);
    return () => changes.removeEventListener(teamId, listener);
  }, [teamId, preparationId, goalId]);
  function filesChanged(file: FileAsset, data?: File) {
    if (data && file.contentTag && file.size === data.size && data.size <= officeLimit) {
      seed.set(fileContent(file.id), data, file.contentTag);
    } else seed.clear();
    if (teamId) notifyTeamFileChanged(teamId, file, data);
    else {
      if (data) remember(file, data);
      else last.current = null;
      catalog.reload();
    }
  }
  function remember(file: FileAsset, data: Blob) {
    last.current = { accountId, id: file.id, version: file.version, digest: digest(data) };
  }
  function savedVersion(file: FileAsset, data: File) {
    setEditFile(null);
    setEditing(null);
    filesChanged(file, data);
    setNotice(file.name + ' v' + file.version + (file.scope === 'PRIVATE'
      ? '을 저장했어요.' : '을 팀 파일에 저장했어요. 기존 회차에 첨부된 버전은 그대로예요.'));
  }
  const editable = (file: FileAsset) => canRevise(file) && (!task || !!canUpload);
  const current = (source: FileAsset) => !!catalog.data?.items.some(item => item.id === source.id && editable(item));

  function closeTrash() {
    setTrashLocation(null);
    trashToggle.current?.focus();
  }

  return <section className={task ? 'catalog-panel task-catalog' : 'team-card catalog-panel'} aria-labelledby={heading}>
    <div className="file-title">
      {task ? <strong id={heading}>업무 첨부</strong> : <h2 id={heading}>{library ? '팀 파일' : meetingId ? '회차 첨부' : '내 파일'}</h2>}
      <div className="file-tools">
        {teamId && !trashOpen && <button className="team-text-button" type="button" onClick={catalog.reload}>
          {task || library ? '새로고침' : '첨부 새로고침'}</button>}
        {!editing && !choosing && <button className="team-text-button file-trash-toggle" type="button"
          ref={trashToggle} disabled={!verified || action.busy} aria-expanded={trashOpen} aria-controls={trashId}
          onClick={() => { setTrashLocation(trashOpen ? null : location); setNotice(''); }}>
          <MobileIcon name="trash" />휴지통
        </button>}
      </div>
    </div>
    {notice && <p className="team-message" role="status">{notice}</p>}
    <div id={trashId} hidden={!trashOpen}>
      {trashOpen && verified && <FileTrash key={location} accountId={accountId} target={uploadTarget(context, null)}
        revision={revision + trashRevision} checkSession={checkSession} close={closeTrash} onChanged={restored => {
          if (restored) {
            closeTrash();
            setNotice(restored.name + ' 파일을 복구했어요.');
          }
          if (teamId) changes.dispatchEvent(new CustomEvent<FileChange>(teamId, { detail: { file: null } }));
          else catalog.reload();
        }} />}
    </div>
    {!trashOpen && <>
    <p className="team-meta">{task ? '첨부한 파일은 팀원 모두가 볼 수 있어요.'
      : library ? '회차 없이도 팀원 누구나 올릴 수 있어요. 업무와 회차에 올린 파일도 여기에 모여요.'
      : meetingId ? '이 회차에 올린 파일은 팀원이 볼 수 있어요.'
      : '나만 보는 파일 보관함이에요. 텍스트와 JPG·PNG 파일은 AI 초안에서 골라 쓸 수 있어요.'}</p>
    {task && catalog.data && !canUpload && <p className="team-meta">이 업무에는 새 파일을 올릴 수 없어요.</p>}
    <div className="team-actions">
      {canUpload && !editing && !choosing && <button className={task || library ? 'team-primary' : 'team-secondary'} disabled={!enabled} type="button"
        onClick={() => { setEditing({ source: null }); setNotice(''); }}>파일 첨부</button>}
      {context.kind === 'meeting' && context.canSelect && !choosing && !editing && <button className="team-secondary" type="button"
        disabled={!verified} onClick={() => setChoosing(true)}>팀 파일 가져오기</button>}
    </div>
    <CatalogStatus catalog={catalog} empty={library ? '팀에 올린 파일이 없어요.' : '첨부한 파일이 없어요.'} />
    {catalog.data && !editing && !choosing && <>
      {catalog.data.items.some(editable) && <p className="team-meta">
        {catalog.data.items.some(item => editable(item) && textFile(item)) && 'UTF-8 TXT·MD·CSV·JSON은 256 KiB까지 웹에서 수정할 수 있어요. '}
        {catalog.data.items.some(item => editable(item) && officeName.test(item.name)) && (compact
          ? '한글·워드·엑셀·PPT는 3 MiB까지 ‘내용 보기’에서 확인하고 수정할 수 있어요. '
          : '한글·워드·엑셀·PPT는 3 MiB까지 본문이나 셀을 바로 수정할 수 있어요. ')}
        기기에서 편집할 때는 파일을 내려받아 수정한 뒤 ‘새 버전 올리기’를 선택하세요.
      </p>}
      <ul className="meeting-preparations catalog-items">
        {catalog.data.items.map(file => <li key={file.id}>
          <strong>{file.name}</strong>
          {!task && file.taskTitle && <p className="team-meta">{file.preparationId ? '회차 준비' : '팀 업무'} · {file.taskTitle}</p>}
          {library && file.scope === 'TEAM' && !file.goalId && <p className="team-meta">팀 공용</p>}
          <p className="team-meta">{file.kind === 'CAPTURE' ? '캡처' : '파일'} · {officeName.test(file.name) || classic.test(file.name)
            ? file.name.split('.').pop()?.toUpperCase() : file.contentType} · v{file.version}
            {' · '}{file.size < 1024 ? fileSize.format(file.size) + ' B' : fileSize.format(file.size / 1024) + ' KiB'}
            {' · '}<SeoulDate value={file.createdAt} /></p>
          <div className="meeting-inline-actions">
            <FileDownload id={file.id} name={file.name} verified={enabled} checkSession={checkSession} seed={seed}
              remember={editable(file) ? data => remember(file, data) : undefined}
              preview={officeName.test(file.name) && (compact || !editable(file))}
              openEditor={(editable(file) && textFile(file) && file.size <= 256 * 1024 ||
                file.kind === 'ATTACHMENT' && officeName.test(file.name) && file.size <= officeLimit) ? edit => {
                // A second read finishing late must never replace an open draft.
                setEditFile(previous => previous?.location === location ? previous : { ...edit, source: file, location });
                setNotice('');
              } : undefined} />
            {teamId && file.meetingId && file.meetingId !== meetingId &&
              <a className="team-text-link" href={meetingPath(teamId, file.meetingId)}>원본 회차</a>}
            {editable(file) && <button className="team-text-button" type="button" disabled={!enabled || !!editing}
              aria-label={file.name + ' 새 버전 올리기'} onClick={() => { setEditing({ source: file }); setNotice(''); }}>
              새 버전 올리기
            </button>}
            {file.canManage && <button className="team-text-button team-danger-text" type="button" disabled={!enabled}
              aria-label={file.name + ' 첨부 철회'} onClick={() => { action.setError(null); setAsking(file); }}>철회</button>}
          </div>
        </li>)}
      </ul>
      <CatalogMore catalog={catalog} />
    </>}
    </>}
    {editFile && editFile.location === location && <editFile.Editor key={editFile.source.id} source={editFile.source}
      target={uploadTarget(context, editFile.source)} accountId={accountId}
      {...revisionAccess(pageChecking, catalog.checking, enabled, current(editFile.source))} checkSession={checkSession}
      prepare={(file, key) => uploadIntent(accountId, uploadTarget(context, editFile.source), editFile.source.kind, editFile.source, file, key)}
      onSaved={savedVersion} onStale={catalog.reload} close={() => setEditFile(null)} />}
    {editing && <UploadEditor key={location}
      source={editing.source} context={context} accountId={accountId}
      last={last}
      reuseTeam={context.kind === 'meeting' && context.canSelect && context.canUpload && enabled && catalog.data
        ? context.teamId : null} selected={catalog.data?.items ?? []}
      onLinked={() => {
        setEditing(null);
        setNotice('기존 팀 파일 버전을 회차에 첨부했어요. 새 파일은 올리지 않았어요.');
        catalog.reload();
      }}
      verified={editing.source ? enabled && current(editing.source) : verified && (!task || !!canUpload)}
      checkSession={checkSession} close={() => setEditing(null)} onStale={catalog.reload}
      onSaved={(file, existing, data) => {
        if (editing.source) return savedVersion(file, data);
        setEditing(null);
        filesChanged(file, data);
        setNotice(existing ? '내 파일에서 ' + file.name + ' v' + file.version + ' 버전을 확인했어요.'
          : task ? file.name + ' 파일을 업무에 첨부했어요.' : library ? file.name + ' 파일을 팀에 공유했어요.' : '파일을 첨부했어요.');
      }} />}
    {choosing && context.kind === 'meeting' && <FilePicker teamId={context.teamId} meetingId={context.meetingId}
      accountId={accountId} verified={verified} checkSession={checkSession} selected={catalog.data?.items ?? []}
      close={() => setChoosing(false)} onSaved={() => {
        setChoosing(false);
        setNotice('선택한 파일 버전을 회차에 첨부했어요.');
        catalog.reload();
      }} />}
    {verified && asking && <ConfirmationDialog title="이 첨부를 철회할까요?"
      description={<>
        <strong><bdi>{asking.name}</bdi></strong><br />
        모든 버전이 즉시 숨겨지고 기존 링크로도 내려받을 수 없어요.<br />
        {asking.scope === 'PRIVATE' ? '철회 후 30일 동안 휴지통에서 복구할 수 있어요.'
          : '권한이 있는 소유자나 팀장이 30일 안에 휴지통에서 복구할 수 있어요. 취소된 회차나 삭제된 업무는 복구가 제한돼요.'}
        {' '}30일이 지나면 순차적으로 영구 삭제돼요.
        {asking.scope !== 'PRIVATE' && <><br />
          다른 회차나 문서에서 한 버전이라도 사용 중이면 모든 버전을 숨긴 채 보관해요.
        </>}
      </>}
      button="첨부 철회" close={() => setAsking(null)} busy={action.busy} error={action.error}
      confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          await revokeFile(asking.id, accountId, signal);
          if (signal.aborted) return;
          setAsking(null);
          setEditing(previous => previous?.source?.rootFileId === asking.rootFileId ? null : previous);
          setNotice('첨부를 철회했어요.');
          filesChanged(asking);
        });
      }} />}
  </section>;
}

function UploadEditor({ source, context, accountId, verified, checkSession, close, onSaved, onStale, last,
  reuseTeam, selected, onLinked }: {
  source: FileAsset | null; context: AttachmentContext; accountId: string; verified: boolean; checkSession: () => void;
  reuseTeam: string | null; selected: FileAsset[]; onLinked: () => void;
  last: RefObject<LastFile | null>;
  close: () => void; onSaved: (file: FileAsset, existing: boolean, data: File) => void; onStale: () => void;
}) {
  const [file, setFile] = useState<File | null>(null);
  const [kind, setKind] = useState<FileKind>(source?.kind ?? 'ATTACHMENT');
  const [invalid, setInvalid] = useState('');
  const [stale, setStale] = useState('');
  const [linkAttempt, setLinkAttempt] = useState(false);
  const [reusePrivate, setReusePrivate] = useState(false);
  const meetingId = context.kind === 'meeting' ? context.meetingId : null;
  const privateUpload = !source && context.kind === 'personal';
  const action = useTeamAction(checkSession);
  const pending = useRef<string | null>(null);
  const kindId = useId();
  const filename = useId();
  const capture = kind === 'CAPTURE';
  return <form className="meeting-editor" aria-label={source ? '새 파일 버전' : '파일 첨부'} onSubmit={event => {
    event.preventDefault();
    if (!file || invalid || stale || !verified || action.busy) return;
    setLinkAttempt(false);
    if (file.size === 0 || file.size > maxBytes) {
      setInvalid(file.size === 0 ? '내용이 있는 파일을 선택해 주세요.' : '첨부 파일은 10 MiB까지 올릴 수 있어요.');
      return;
    }
    void action.run(async signal => {
      const target = uploadTarget(context, source);
      const reuse = privateUpload && reusePrivate;
      const prior = last.current;
      if (!pending.current && source && source.size === file.size && source.name === file.name &&
          prior?.accountId === accountId && prior.id === source.id && prior.version === source.version) {
        const [original, next] = await Promise.all([prior.digest, digest(file)]);
        if (signal.aborted) return;
        if (original && next && original.every((byte, i) => byte === next[i])) {
          setInvalid('원본과 내용이 같아요. 수정한 파일을 선택해 주세요.');
          return;
        }
      }
      const intent = await uploadIntent(accountId, target, kind, source, file, pending.current, reuse);
      if (signal.aborted) return;
      const retry = intent.recovered || pending.current === intent.key;
      pending.current = intent.key;
      try {
        const saved = await uploadFile(file, target, kind, source?.id ?? null, accountId, intent.key, signal, reuse);
        intent.complete();
        if (!signal.aborted) onSaved(saved.file, reuse && !saved.created, file);
      } catch (error) {
        if (!signal.aborted && ('preparationId' in target || 'goalId' in target) &&
            (hasErrorStatus(error, 403, 404) || error instanceof TeamApiError && error.code === 'INVALID_MEETING_STATE')) {
          intent.complete();
          pending.current = null;
          setStale('업무나 담당자가 바뀌었을 수 있어요. 닫은 뒤 업무를 다시 확인해 주세요.');
          onStale();
        } else if (!signal.aborted && hasErrorStatus(error, 409, 404)) {
          if (!source && retry && error instanceof TeamApiError && error.status === 404 && error.code === 'NOT_FOUND') {
            // A revoked upload can never return its original result. Require an explicit new selection.
            intent.complete();
            pending.current = null;
            setStale('이전 첨부를 확인할 수 없어 재시도를 중단했어요. 닫은 뒤 목록과 권한을 확인하고, 새로 올리려면 파일을 다시 선택해 주세요.');
          } else {
            setStale('최신 파일 목록에서 원본을 다시 선택해 주세요.');
          }
          onStale();
        }
        throw error;
      }
    });
  }}>
    <fieldset className="meeting-plain meeting-fields" disabled={!verified || action.busy}>
      {source ? <p className="team-meta">{source.name} v{source.version}의 다음 버전으로 저장할 수정본을 선택하세요.</p> : <div className="meeting-field">
        <label htmlFor={kindId}>첨부 종류</label>
        <select id={kindId} value={kind} onChange={event => {
          setKind(event.target.value as FileKind);
          setReusePrivate(false);
          setLinkAttempt(false);
          pending.current = null;
          action.setError(null);
        }}>
          <option value="ATTACHMENT">파일</option>
          <option value="CAPTURE">캡처</option>
        </select>
      </div>}
      <label htmlFor={filename}>첨부할 파일</label>
      <input autoFocus id={filename} type="file" accept={capture ? '.png,.jpg,.jpeg' : '.pdf,.png,.jpg,.jpeg,.txt,.md,.csv,.json,.webp,.hwp,.hwpx,.docx,.xlsx,.pptx,.doc,.xls,.ppt'}
        required onChange={event => {
          setFile(event.target.files?.[0] ?? null);
          setReusePrivate(false);
          setLinkAttempt(false);
          setInvalid('');
          pending.current = null;
          action.setError(null);
        }} />
      <p className="team-meta">{capture ? 'PNG 또는 JPEG' : '한글(HWP·HWPX), 워드, 엑셀, PPT, PDF, PNG, JPEG, WebP 또는 UTF-8 TXT·MD·CSV·JSON'} · 최대 10 MiB</p>
      {!capture && <p className="team-meta">웹 본문 편집은 HWP 5·HWPX·DOCX·XLSX·PPTX 중 3 MiB 이하 문서에서 지원해요.
        구형 DOC·XLS·PPT는 기기에서 수정한 뒤 올려 주세요. 암호나 매크로가 있는 문서는 제한돼요.</p>}
      {privateUpload && file && <>
        <label className="meeting-check">
          <input type="checkbox" checked={reusePrivate} disabled={!!stale} onChange={event => {
            setReusePrivate(event.target.checked);
            pending.current = null;
            action.setError(null);
          }} />
          동일한 개인 파일이면 기존 버전 사용
        </label>
        <p className="team-meta">파일은 전송돼요. 이름·크기·형식·종류가 같은 최신 버전 최대 4개를 확인해 내용까지 같으면 기존 파일을 사용해요.</p>
      </>}
      {!source && reuseTeam && meetingId && file && file.size > 0 && file.size <= maxBytes
        && file.type && (!capture || ['image/jpeg', 'image/png'].includes(file.type))
        && !stale && !action.error && <ReuseOptions
          key={JSON.stringify([reuseTeam, kind, file.name, file.size, file.type])}
          teamId={reuseTeam} file={file} kind={kind} selected={selected} checkSession={checkSession}
          link={id => void action.run(async signal => {
            setLinkAttempt(true);
            try {
              await selectFile(reuseTeam, meetingId, id, accountId, signal);
              if (!signal.aborted) onLinked();
            } catch (error) {
              if (!signal.aborted && hasErrorStatus(error, 403, 404)) onStale();
              throw error;
            }
          })} />}
      {invalid && <p className="team-message team-error" role="alert">{invalid}</p>}
      {stale && <p role="status">{stale}</p>}
    </fieldset>
    <div className="team-actions">
      <button className="team-primary" disabled={!verified || action.busy || !!stale || !!invalid}>{action.busy ? (linkAttempt ? '연결 중' : '업로드 중')
        : !linkAttempt && action.error != null && isUncertainWrite(action.error) ? '다시 올리기' : '업로드'}</button>
      <button type="button" className="team-secondary" disabled={action.busy} onClick={close}>닫기</button>
    </div>
    <RequestError error={action.error} />
  </form>;
}

// Compare only visible catalog metadata. Selecting a local file sends no bytes or filename.
function ReuseOptions({ teamId, file, kind, selected, checkSession, link }: {
  teamId: string; file: File; kind: FileKind; selected: FileAsset[];
  checkSession: () => void; link: (id: string) => void;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) =>
    getLatestTeamFiles(teamId, cursor, signal), [teamId]);
  const catalog = useCatalog(read, true, checkSession);
  if (catalog.error || catalog.more.error) return <p role="status" className="team-meta">
    팀 파일을 확인하지 못했어요. 회차 목록과 접근 권한을 확인해 주세요.
  </p>;
  if (!catalog.data || catalog.checking) return <p role="status" className="team-meta">팀 파일 확인 중</p>;
  const matches = catalog.data.items.filter(item => (item.scope === 'TEAM' || item.scope === 'MEETING' && item.meetingId) && item.latest && item.canManage
    && item.kind === kind && item.contentType === file.type && item.name === file.name && item.size === file.size
    && !selected.some(current => current.id === item.id));
  if (!matches.length && !catalog.data.nextCursor) return null;
  return <div className="file-reuse">
    {matches.length > 0 && <>
      <strong role="status">이름과 크기가 같은 팀 파일이 있어요</strong>
      <p className="team-meta">내용은 다를 수 있어요. 기존 버전을 연결하거나 아래에서 새 파일을 올리세요.</p>
      <ul className="meeting-preparations">{matches.map(item => <li key={item.id}>
        <strong>{item.name} · v{item.version}</strong>
        <p className="team-meta">{fileSize.format(item.size)} B · <SeoulDate value={item.createdAt} /></p>
        <button type="button" className="team-secondary" onClick={() => link(item.id)}>이 버전 연결</button>
      </li>)}</ul>
    </>}
    {catalog.data.nextCursor && <button type="button" className="team-text-button" disabled={catalog.more.busy}
      onClick={catalog.loadMore}>다음 팀 파일에서도 찾기</button>}
  </div>;
}

function FilePicker({ teamId, meetingId, accountId, verified, checkSession, selected, close, onSaved }: {
  teamId: string; meetingId: string; accountId: string; verified: boolean; checkSession: () => void;
  selected: FileAsset[]; close: () => void; onSaved: () => void;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) => getLatestTeamFiles(teamId, cursor, signal), [teamId]);
  const catalog = useCatalog(read, true, checkSession);
  const action = useTeamAction(checkSession);
  return <div className="meeting-summary-block">
    <h3>팀의 최신 파일 버전</h3>
    <CatalogStatus catalog={catalog} empty="선택할 팀 파일이 없어요." />
    <ul className="meeting-preparations catalog-items">
      {catalog.data?.items.map(item => <li key={item.id}>
        <strong>{item.name} · v{item.version}</strong>
        <div className="team-actions">
          <button type="button" className="team-secondary" aria-label={item.name + ' v' + item.version + ' 첨부'}
            disabled={!verified || catalog.checking || action.busy || selected.some(file => file.id === item.id)}
            onClick={() => void action.run(async signal => {
              await selectFile(teamId, meetingId, item.id, accountId, signal);
              if (!signal.aborted) onSaved();
            })}>{selected.some(file => file.id === item.id) ? '첨부됨' : '이 버전 첨부'}</button>
        </div>
      </li>)}
    </ul>
    <CatalogMore catalog={catalog} />
    <RequestError error={action.error} />
    <button type="button" className="team-text-button" onClick={close}>선택 닫기</button>
  </div>;
}

export function CatalogStatus<T>({ catalog, empty }: { catalog: ReturnType<typeof useCatalog<T>>; empty: string }) {
  if (catalog.error != null) return <>
    <RequestError error={catalog.error} />
    <button type="button" className="team-secondary" onClick={catalog.reload}>목록 다시 불러오기</button>
  </>;
  if (catalog.result.kind === 'loading') return <p role="status">불러오는 중이에요.</p>;
  return catalog.data?.items.length === 0 ? <p>{empty}</p> : null;
}

export function CatalogMore<T>({ catalog }: { catalog: ReturnType<typeof useCatalog<T>> }) {
  return <>
    {catalog.data?.nextCursor && <button type="button" className="team-secondary"
      disabled={catalog.checking || catalog.more.busy} onClick={catalog.loadMore}>더 보기</button>}
    <RequestError error={catalog.more.error} />
  </>;
}
