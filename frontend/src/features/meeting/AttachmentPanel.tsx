import { useCallback, useId, useRef, useState } from 'react';
import { fileContent, getAttachments, getLatestTeamFiles, revokeFile, selectFile, uploadFile } from './catalogApi';
import type { FileAsset, FileKind } from './catalogApi';
import type { useFileEntry } from './useFileEntry';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { hasErrorStatus, isUncertainWrite } from './meetingApi';
import { TeamApiError } from '../../shared/api/http';
import { useTeamFile } from '../../shared/api/useTeamFile';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { meetingPath } from '../../teamEntry';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamAction } from '../../shared/api/useTeamRequests';

const maxBytes = 10 * 1024 * 1024;
const fileSize = new Intl.NumberFormat('ko-KR', { maximumFractionDigits: 1 });

export function FileDownload({ id, name, label = name, verified, checkSession }: {
  id: string; name: string; label?: string; verified: boolean; checkSession: () => void;
}) {
  const action = useTeamAction(checkSession);
  const readFile = useTeamFile(fileContent(id));
  return <>
    <button className="team-text-button" type="button" aria-label={label + ' 내려받기'} disabled={!verified || action.busy}
      onClick={() => void action.run(async signal => {
        const data = await readFile(signal);
        if (signal.aborted) return;
        const url = URL.createObjectURL(data);
        const download = document.createElement('a');
        download.href = url;
        download.download = name;
        download.click();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
      })}>{action.busy ? '불러오는 중' : '내려받기'}</button>
    <RequestError error={action.error} />
  </>;
}

type AttachmentContext =
  | { kind: 'personal' }
  | { kind: 'team'; teamId: string }
  | { kind: 'meeting'; teamId: string; meetingId: string; canUpload: boolean; canSelect: boolean };

export function AttachmentPanel({ revision = 0, context, accountId, verified, checkSession, fileEntry }: {
  fileEntry?: ReturnType<typeof useFileEntry>;
  revision?: number; context: AttachmentContext; accountId: string; verified: boolean; checkSession: () => void;
}) {
  const teamId = context.kind === 'personal' ? null : context.teamId;
  const meetingId = context.kind === 'meeting' ? context.meetingId : null;
  const library = context.kind === 'team';
  const heading = useId();
  const action = useTeamAction(checkSession);
  const [editing, setEditing] = useState<{ source: FileAsset | null } | null>(null);
  const [asking, setAsking] = useState<FileAsset | null>(null);
  const [choosing, setChoosing] = useState(false);
  const [notice, setNotice] = useState('');
  const read = useCallback((cursor: string | null, signal: AbortSignal) => {
    if (library && teamId) return getLatestTeamFiles(teamId, cursor, signal);
    if (!cursor && fileEntry) return fileEntry.read('attachments', signal);
    return getAttachments(meetingId, cursor, signal, accountId);
  }, [library, teamId, meetingId, accountId, fileEntry]);
  const local = useCatalog(read, true, checkSession, revision);
  const catalog = fileEntry ? { ...local, reload: fileEntry.reload } : local;
  const enabled = verified && !catalog.checking && !action.busy;
  const canUpload = context.kind === 'personal' || (context.kind === 'meeting' && context.canUpload);

  return <section className="team-card catalog-panel" aria-labelledby={heading}>
    <div className="file-title"><h2 id={heading}>{library ? '팀 파일' : meetingId ? '회차 첨부' : '내 파일'}</h2>{meetingId && <button className="team-text-button" type="button" onClick={catalog.reload}>첨부 새로고침</button>}</div>
    <p className="team-meta">{library ? '회차에 올린 파일을 모아 보고 다른 회차에서 다시 쓸 수 있어요.'
      : meetingId ? '이 회차에 올린 파일은 팀원이 볼 수 있어요.'
      : '나만 보는 파일 보관함이에요. 텍스트와 JPG·PNG 파일은 AI 초안에서 골라 쓸 수 있어요.'}</p>
    <div className="team-actions">
      {canUpload && !editing && !choosing && <button className="team-secondary" disabled={!enabled} type="button"
        onClick={() => { setEditing({ source: null }); setNotice(''); }}>파일 첨부</button>}
      {context.kind === 'meeting' && context.canSelect && !choosing && !editing && <button className="team-secondary" type="button"
        disabled={!verified} onClick={() => setChoosing(true)}>팀 파일 가져오기</button>}
    </div>
    <CatalogStatus catalog={catalog} empty={library ? '팀에 올린 파일이 없어요.' : '첨부한 파일이 없어요.'} />
    {catalog.data && !editing && !choosing && <>
      <ul className="meeting-preparations catalog-items">
        {catalog.data.items.map(file => <li key={file.id}>
          <strong>{file.name}</strong>
          <p className="team-meta">{file.kind === 'CAPTURE' ? '캡처' : '파일'} · {file.contentType} · v{file.version}
            {' · '}{file.size < 1024 ? fileSize.format(file.size) + ' B' : fileSize.format(file.size / 1024) + ' KiB'}
            {' · '}<SeoulDate value={file.createdAt} /></p>
          <div className="meeting-inline-actions">
            <FileDownload id={file.id} name={file.name} verified={enabled} checkSession={checkSession} />
            {teamId && file.meetingId && file.meetingId !== meetingId &&
              <a className="team-text-link" href={meetingPath(teamId, file.meetingId)}>원본 회차</a>}
            {file.canManage && file.latest && <button className="team-text-button" type="button" disabled={!enabled || !!editing}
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
    {editing && <UploadEditor key={JSON.stringify([accountId, teamId, meetingId])}
      source={editing.source} meetingId={meetingId} accountId={accountId}
      reuseTeam={context.kind === 'meeting' && context.canSelect && context.canUpload && enabled && catalog.data
        ? context.teamId : null} selected={catalog.data?.items ?? []}
      onLinked={() => {
        setEditing(null);
        setNotice('기존 팀 파일 버전을 회차에 첨부했어요. 새 파일은 올리지 않았어요.');
        catalog.reload();
      }}
      verified={verified} checkSession={checkSession} close={() => setEditing(null)} onStale={catalog.reload}
      onSaved={(file, existing) => {
        setEditing(null);
        catalog.reload();
        setNotice(editing.source
          ? file.name + ' v' + file.version + (file.scope === 'MEETING' ? '을 팀 파일에 저장했어요. 회차에서 사용할 버전을 선택할 수 있어요.' : '을 저장했어요.')
          : existing ? '내 파일에서 ' + file.name + ' v' + file.version + ' 버전을 확인했어요.' : '파일을 첨부했어요.');
      }} />}
    {choosing && context.kind === 'meeting' && <FilePicker teamId={context.teamId} meetingId={context.meetingId}
      accountId={accountId} verified={verified} checkSession={checkSession} selected={catalog.data?.items ?? []}
      close={() => setChoosing(false)} onSaved={() => {
        setChoosing(false);
        setNotice('선택한 파일 버전을 회차에 첨부했어요.');
        catalog.reload();
      }} />}
    {verified && asking && <ConfirmationDialog title="이 첨부를 철회할까요?"
      description="이 파일의 모든 버전이 숨겨지고 기존 다운로드 링크가 닫혀요."
      button="첨부 철회" close={() => setAsking(null)} busy={action.busy} error={action.error}
      confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          await revokeFile(asking.id, accountId, signal);
          if (signal.aborted) return;
          setAsking(null);
          setEditing(previous => previous?.source?.rootFileId === asking.rootFileId ? null : previous);
          setNotice('첨부를 철회했어요.');
          catalog.reload();
        });
      }} />}
    {notice && <p className="team-message" role="status">{notice}</p>}
  </section>;
}

function UploadEditor({ source, meetingId, accountId, verified, checkSession, close, onSaved, onStale,
  reuseTeam, selected, onLinked }: {
  source: FileAsset | null; meetingId: string | null; accountId: string; verified: boolean; checkSession: () => void;
  reuseTeam: string | null; selected: FileAsset[]; onLinked: () => void;
  close: () => void; onSaved: (file: FileAsset, existing: boolean) => void; onStale: () => void;
}) {
  const [file, setFile] = useState<File | null>(null);
  const [kind, setKind] = useState<FileKind>(source?.kind ?? 'ATTACHMENT');
  const [invalid, setInvalid] = useState('');
  const [stale, setStale] = useState('');
  const [linkAttempt, setLinkAttempt] = useState(false);
  const [reusePrivate, setReusePrivate] = useState(false);
  const privateUpload = !source && !meetingId;
  const action = useTeamAction(checkSession);
  const pending = useRef<string | null>(null);
  const kindId = useId();
  const filename = useId();
  const capture = kind === 'CAPTURE';
  return <form className="meeting-editor" aria-label={source ? '새 파일 버전' : '파일 첨부'} onSubmit={event => {
    event.preventDefault();
    if (!file || stale || !verified || action.busy) return;
    setLinkAttempt(false);
    if (file.size === 0 || file.size > maxBytes) {
      setInvalid(file.size === 0 ? '내용이 있는 파일을 선택해 주세요.' : '첨부 파일은 10 MiB까지 올릴 수 있어요.');
      return;
    }
    void action.run(async signal => {
      const target = source ? source.meetingId : meetingId;
      const reuse = privateUpload && reusePrivate;
      // Preserve the exact pre-existing retry scope unless this request opted in.
      const scope = JSON.stringify([target, source?.id, kind, ...(reuse ? ['reusePrivate'] : [])]);
      const intent = await pendingWrite(accountId, 'files', scope, pending.current ?? crypto.randomUUID(), file);
      if (signal.aborted) return;
      const retry = intent.recovered || pending.current === intent.key;
      pending.current = intent.key;
      try {
        const saved = await uploadFile(file, target, kind, source?.id ?? null, accountId, intent.key, signal, reuse);
        intent.complete();
        if (!signal.aborted) onSaved(saved.file, reuse && !saved.created);
      } catch (error) {
        if (!signal.aborted && hasErrorStatus(error, 409, 404)) {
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
      {source ? <p className="team-meta">{source.name} v{source.version}의 다음 버전</p> : <div className="meeting-field">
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
      <input autoFocus id={filename} type="file" accept={capture ? '.png,.jpg,.jpeg' : '.pdf,.png,.jpg,.jpeg,.txt,.md,.csv,.json,.webp'}
        required onChange={event => {
          setFile(event.target.files?.[0] ?? null);
          setReusePrivate(false);
          setLinkAttempt(false);
          setInvalid('');
          pending.current = null;
          action.setError(null);
        }} />
      <p className="team-meta">{capture ? 'PNG 또는 JPEG' : 'PDF, PNG, JPEG, WebP 또는 UTF-8 TXT·MD·CSV·JSON'} · 최대 10 MiB</p>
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
      <div className="team-actions">
        <button className="team-primary" disabled={!!stale}>{action.busy ? (linkAttempt ? '연결 중' : '업로드 중')
          : !linkAttempt && action.error != null && isUncertainWrite(action.error) ? '다시 올리기' : '업로드'}</button>
        <button type="button" className="team-secondary" onClick={close}>닫기</button>
      </div>
    </fieldset>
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
  const matches = catalog.data.items.filter(item => item.scope === 'MEETING' && item.meetingId && item.latest && item.canManage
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
