import { RichText } from '../RichText';
import { lazy, Suspense, useCallback, useId, useRef, useState } from 'react';
import { CatalogMore, CatalogStatus } from './AttachmentPanel';
import { archiveTemplate, createTemplate, getMeetingTemplates, getTemplates, getTemplateVersion, getTemplateVersions, reviseTemplate, selectTemplate } from './catalogApi';
import type { TeamTemplate, TemplateKind, TemplateVersion } from './catalogApi';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { hasErrorStatus } from './meetingApi';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { downloadText, templateFile } from './TemplateWorkText';

const TemplateWork = lazy(() => import('./TemplateWork'));
const TextImport = lazy(() => import('./TemplateWorkImport'));

const kinds: Record<TemplateKind, string> = {
  STUDY_AGENDA: '스터디 안건', PROJECT_AGENDA: '프로젝트 안건', MINUTES: '회의록', PRESENTATION: '발표', REFLECTION: '회고',
};
type Access = { teamId: string; accountId: string; verified: boolean; checkSession: () => void };

export function TeamTemplateLibrary({ teamId, accountId, leader, verified, checkSession }: Access & { leader: boolean }) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) => getTemplates(teamId, cursor, signal), [teamId]);
  const catalog = useCatalog(read, true, checkSession);
  const action = useTeamAction(checkSession);
  const [creating, setCreating] = useState(false);
  const [open, setOpen] = useState<string | null>(null);
  const [archiving, setArchiving] = useState<TeamTemplate | null>(null);
  const [work, setWork] = useState<TemplateVersion | null>(null);
  const [notice, setNotice] = useState('');
  const enabled = verified && !catalog.checking;
  const access = { teamId, accountId, verified: enabled, checkSession };

  return <section className="team-card catalog-panel" aria-label="팀 양식">
    <h2>팀 양식</h2>
    <p className="team-meta">팀원 누구나 양식을 채워 내려받거나 팀 파일로 공유할 수 있어요.</p>
    <CatalogStatus catalog={catalog} empty="등록된 팀 양식이 없어요." />
    {action.busy && !archiving && <p role="status">양식 본문을 불러오고 있어요.</p>}
    {leader && !creating && <button type="button" className="team-secondary" disabled={!enabled}
      onClick={() => { setCreating(true); setNotice(''); }}>양식 만들기</button>}
    {leader && creating && <TemplateEditor {...access} close={() => setCreating(false)} saved={() => {
      setCreating(false);
      setNotice('양식 v1을 저장했어요.');
      catalog.reload();
    }} stale={catalog.reload} />}
    <ul className="meeting-preparations catalog-items">
      {catalog.data?.items.map(template => <li key={template.id}>
        <strong>{template.title}</strong>
        <p className="team-meta">{kinds[template.kind]} · 최신 v{template.version}</p>
        <div className="team-actions">
          {open !== template.id && <button type="button" className="team-secondary" disabled={!enabled || action.busy || !!work}
            onClick={() => void action.run(async signal => {
              const version = await getTemplateVersion(teamId, template.id, template.latestVersionId, signal);
              if (!signal.aborted) setWork(version);
            })}>이 양식으로 작성</button>}
          <button type="button" className="team-text-button" aria-expanded={open === template.id} disabled={!enabled || action.busy}
            aria-label={template.title + ' 버전 보기'} onClick={() => setOpen(open === template.id ? null : template.id)}>
            {open === template.id ? '이력 닫기' : '버전 보기'}
          </button>
          {leader && <button type="button" className="team-text-button" disabled={!enabled || action.busy}
            aria-label={template.title + ' 보관'} onClick={() => { action.setError(null); setArchiving(template); }}>보관</button>}
        </div>
        {open === template.id && <TemplateVersions key={template.id + ':' + template.version}
          {...access} template={template} canEdit={leader} onWrite={setWork} onSaved={() => {
            action.setError(null);
            catalog.reload();
            setNotice('새 버전을 저장했어요.');
          }} />}
      </li>)}
    </ul>
    <CatalogMore catalog={catalog} />
    {work && <Suspense fallback={<p role="status">작성 화면을 열고 있어요.</p>}>
      <TemplateWork {...access} version={work} close={() => setWork(null)} />
    </Suspense>}
    {verified && archiving && <ConfirmationDialog title="이 양식을 보관할까요?"
      description="새 회차에서 고르는 목록과 검색에서 숨겨져요. 회차에 연결된 버전은 계속 열 수 있어요."
      button="양식 보관" close={() => setArchiving(null)} busy={action.busy} error={action.error} confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          try {
            await archiveTemplate(teamId, archiving, accountId, signal);
            if (signal.aborted) return;
            setArchiving(null);
            setNotice('양식을 보관했어요.');
            catalog.reload();
          } catch (error) {
            if (!signal.aborted && hasErrorStatus(error, 409, 404)) {
              setArchiving(null);
              catalog.reload();
            }
            throw error;
          }
        });
      }} />}
    {archiving === null && <RequestError error={action.error} />}
    {notice && <p className="team-message" role="status">{notice}</p>}
  </section>;
}

function VersionTools({ version, disabled, write }: {
  version: TemplateVersion; disabled: boolean; write: (version: TemplateVersion) => void;
}) {
  return <>
    <button type="button" className="team-secondary" disabled={disabled}
      onClick={() => write(version)}>이 양식으로 작성</button>
    <button type="button" className="team-text-button" disabled={disabled}
      onClick={() => downloadText(templateFile(version.title + ' v' + version.number, version.body, 'md'))}>
      원본 내려받기
    </button>
  </>;
}

function TemplateVersions({ teamId, accountId, verified, checkSession, template, canEdit, onSaved, onSelect, onWrite }: Access & {
  template: TeamTemplate; canEdit?: boolean; onSaved?: () => void; onSelect?: (version: TemplateVersion) => void;
  onWrite?: (version: TemplateVersion) => void;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) =>
    getTemplateVersions(teamId, template.id, cursor, signal), [teamId, template.id]);
  const catalog = useCatalog(read, true, checkSession);
  const [editing, setEditing] = useState<TemplateVersion | null>(null);

  return <div className="meeting-summary-block">
    <CatalogStatus catalog={catalog} empty="양식 버전이 없어요." />
    {catalog.data?.items.map(version => <div className="catalog-version" key={version.id}>
      <details>
        <summary>v{version.number} · {version.title}</summary>
        <p className="team-meta"><SeoulDate value={version.createdAt} /></p>
        <RichText text={version.body} />
      </details>
      <div className="team-actions">
        {onWrite && <VersionTools version={version} disabled={!verified || catalog.checking} write={onWrite} />}
        {onSelect && <button type="button" className="team-secondary" disabled={!verified || catalog.checking}
          aria-label={version.title + ' v' + version.number + ' 회차에 연결'} onClick={() => onSelect(version)}>이 버전 연결</button>}
        {canEdit && !editing && version.id === template.latestVersionId && <button type="button" className="team-secondary"
          disabled={!verified || catalog.checking} onClick={() => setEditing(version)}>새 버전 편집</button>}
      </div>
    </div>)}
    <CatalogMore catalog={catalog} />
    {editing && <TemplateEditor teamId={teamId} accountId={accountId} verified={verified} checkSession={checkSession}
      base={{ template, version: editing }} close={() => setEditing(null)} saved={() => {
        setEditing(null);
        onSaved?.();
      }} stale={catalog.reload} refreshLatest={onSaved} />}
  </div>;
}

function TemplateEditor({ teamId, accountId, verified, checkSession, base, close, saved, stale, refreshLatest }: Access & {
  base?: { template: TeamTemplate; version: TemplateVersion }; close: () => void;
  saved: () => void; stale: () => void; refreshLatest?: () => void;
}) {
  const [title, setTitle] = useState(base?.version.title ?? '');
  const [body, setBody] = useState(base?.version.body ?? '');
  const [kind, setKind] = useState<TemplateKind>('STUDY_AGENDA');
  const [conflict, setConflict] = useState(false);
  const [importing, setImporting] = useState(false);
  const action = useTeamAction(checkSession);
  const kindId = useId();
  const titleId = useId();
  const bodyId = useId();
  const pending = useRef<string | null>(null);
  const unchanged = base && title.trim() === base.version.title.trim() && body.trim() === base.version.body.trim();
  const canSave = !!(verified && !action.busy && !importing && !conflict && !unchanged && title.trim() && body.trim());

  function change() { pending.current = null; action.setError(null); }

  return <form className="meeting-editor" aria-label={base ? '새 양식 버전' : '양식 만들기'} onSubmit={event => {
    event.preventDefault();
    if (!canSave) return;
    const key = pending.current ??= crypto.randomUUID();
    void action.run(async signal => {
      try {
        if (base) {
          await reviseTemplate(teamId, base.template.id, accountId, { title, body, expectedVersion: base.version.number }, key, signal);
        } else {
          await createTemplate(teamId, accountId, { title, body, kind }, key, signal);
        }
        if (!signal.aborted) saved();
      } catch (error) {
        if (!signal.aborted && hasErrorStatus(error, 409, 404)) {
          setConflict(true);
          stale();
        }
        throw error;
      }
    });
  }}>
    <fieldset className="meeting-plain meeting-fields" disabled={!verified || action.busy}>
      <div className="meeting-field">
        <label htmlFor={titleId}>양식 제목</label>
        <input id={titleId} autoFocus required maxLength={120} value={title}
          onChange={event => { setTitle(event.target.value); change(); }} />
      </div>
      {!base && <div className="meeting-field">
        <label htmlFor={kindId}>양식 종류</label>
        <select id={kindId} value={kind} onChange={event => { setKind(event.target.value as TemplateKind); change(); }}>
          {Object.entries(kinds).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select>
      </div>}
      <div className="meeting-field">
        <label htmlFor={bodyId}>양식 본문</label>
        <textarea id={bodyId} required readOnly={importing} maxLength={4000} rows={5} value={body}
          onChange={event => { setBody(event.target.value); change(); }} />
      </div>
      <Suspense fallback={null}>
        <TextImport body={body} maxLength={4000} onPending={setImporting} apply={text => { setBody(text); change(); }} />
      </Suspense>
      {conflict && <p role="status">입력한 내용을 확인한 뒤 최신 양식을 열 수 있어요.</p>}
      <div className="team-actions">
        <button className="team-primary" disabled={!canSave}>{base ? '새 버전 저장' : '양식 저장'}</button>
        {conflict && refreshLatest && <button type="button" className="team-secondary" onClick={() => {
          close();
          refreshLatest();
        }}>최신 양식 열기</button>}
        <button type="button" className="team-secondary" onClick={close}>닫기</button>
      </div>
    </fieldset>
    <RequestError error={action.error} />
  </form>;
}

export function MeetingTemplates({ teamId, meetingId, accountId, verified, checkSession, canSelect, canUpload }: Access & {
  meetingId: string; canSelect: boolean; canUpload: boolean;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) =>
    getMeetingTemplates(teamId, meetingId, cursor, signal), [teamId, meetingId]);
  const catalog = useCatalog(read, true, checkSession);
  const [choosing, setChoosing] = useState(false);
  const [work, setWork] = useState<TemplateVersion | null>(null);
  const [notice, setNotice] = useState('');
  return <section className="team-card catalog-panel" aria-label="회차 양식">
    <h2>회차 양식</h2>
    <CatalogStatus catalog={catalog} empty="회차에 연결된 양식이 없어요." />
    <ul className="meeting-preparations catalog-items">
      {catalog.data?.items.map(({ version, kind }) => <li key={version.id}>
        <details>
          <summary>{version.title} · v{version.number}</summary>
          <p className="team-meta">{kinds[kind]} · <SeoulDate value={version.createdAt} /></p>
          <RichText text={version.body} />
        </details>
        <div className="team-actions">
          <VersionTools version={version} disabled={!verified || catalog.checking || !!work} write={setWork} />
        </div>
      </li>)}
    </ul>
    <CatalogMore catalog={catalog} />
    {work && <Suspense fallback={<p role="status">작성 화면을 열고 있어요.</p>}>
      <TemplateWork teamId={teamId} accountId={accountId} verified={verified && !catalog.checking}
        checkSession={checkSession} meetingId={meetingId} canUpload={canUpload}
        version={work} close={() => setWork(null)} />
    </Suspense>}
    {canSelect && !choosing && <button type="button" className="team-secondary" disabled={!verified}
      onClick={() => setChoosing(true)}>팀 양식 선택</button>}
    {choosing && canSelect && <TemplatePicker teamId={teamId} accountId={accountId} meetingId={meetingId}
      verified={verified} checkSession={checkSession} close={() => setChoosing(false)}
      saved={version => {
        setNotice(version.title + ' v' + version.number + '을 회차에 연결했어요.');
        setChoosing(false);
        catalog.reload();
      }} />}
    {notice && <p className="team-message" role="status">{notice}</p>}
  </section>;
}

function TemplatePicker({ teamId, meetingId, accountId, verified, checkSession, close, saved }: Access & {
  meetingId: string; close: () => void; saved: (version: TemplateVersion) => void;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) => getTemplates(teamId, cursor, signal), [teamId]);
  const catalog = useCatalog(read, true, checkSession);
  const action = useTeamAction(checkSession);
  const [open, setOpen] = useState<string | null>(null);

  return <div className="meeting-summary-block">
    <h3>연결할 양식 버전</h3>
    <CatalogStatus catalog={catalog} empty="선택할 팀 양식이 없어요." />
    <ul className="meeting-preparations catalog-items">
      {catalog.data?.items.map(template => <li key={template.id}>
        <button type="button" className="team-text-button" aria-expanded={open === template.id}
          onClick={() => setOpen(open === template.id ? null : template.id)}>{template.title} · 최신 v{template.version}</button>
        {open === template.id && <TemplateVersions teamId={teamId} accountId={accountId} template={template}
          verified={verified && !action.busy} checkSession={checkSession} onSelect={version => void action.run(async signal => {
            await selectTemplate(teamId, meetingId, version.id, accountId, signal);
            if (!signal.aborted) saved(version);
          })} />}
      </li>)}
    </ul>
    <CatalogMore catalog={catalog} />
    <RequestError error={action.error} />
    <button type="button" className="team-text-button" onClick={close}>선택 닫기</button>
  </div>;
}
