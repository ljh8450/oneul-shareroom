import { RichText } from '../RichText';
import { useCallback, useId, useRef, useState } from 'react';
import { CatalogMore, CatalogStatus, FileDownload } from './AttachmentPanel';
import { getTemplateVersion } from './catalogApi';
import { downloadText, templateFile } from './TemplateWorkText';
import { MeetingDraftSources } from './MeetingDraftSources';
import { RequestError } from '../../shared/ui/RequestError';
import { createDraft, getDraft, getDrafts, rebuildDraft, shareDraft, updateDraft } from './meetingDraftApi';
import type { Draft, DraftBlock, DraftKind, DraftPurpose, DraftRole, DraftSelection, Interview } from './meetingDraftApi';
import { hasErrorStatus } from './meetingApi';
import type { Material } from './meetingApi';
import { TeamApiError } from '../../shared/api/http';
import { teamApiPath } from '../team/teamApi';
import { meetingPath } from '../../teamEntry';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamAction } from '../../shared/api/useTeamRequests';

const purposes: Record<DraftPurpose, string> = { STUDY: '스터디', PROJECT: '프로젝트' };
const roles: Record<DraftRole, string> = { FACILITATOR: '진행자', PRESENTER: '발표자' };
const emptySelection: DraftSelection = { templateVersionId: null, sourceMaterialIds: [], sourceFileIds: [] };

type DraftAccess = {
  teamId: string; meetingId: string; accountId: string; verified: boolean;
  checkSession: () => void; linkedMaterials: Material[];
};
type Editor = { kind: 'create'; draftKind: DraftKind } | { kind: 'edit'; draft: Draft };

export function MeetingDraftPanel({ membershipId, canWrite, ...access }: DraftAccess & {
  membershipId: string; canWrite: boolean;
}) {
  const { teamId, meetingId, verified, checkSession } = access;
  const read = useCallback((cursor: string | null, signal: AbortSignal) => getDrafts(teamId, meetingId, cursor, signal),
    [teamId, meetingId]);
  const catalog = useCatalog(read, true, checkSession);
  const [editor, setEditor] = useState<Editor | null>(null);
  const [notice, setNotice] = useState('');
  const action = useTeamAction(checkSession);
  const heading = useRef<HTMLHeadingElement>(null);

  function close() {
    setEditor(null);
    requestAnimationFrame(() => heading.current?.focus());
  }

  const latest = (message: string) => { setNotice(message); catalog.reload(); };

  return <section className="team-card catalog-panel" aria-label="회의 준비 문서">
    <h2 ref={heading} tabIndex={-1}>회의 준비 문서</h2>
    {canWrite && !editor && <div className="team-actions">
      <button type="button" className="team-secondary" disabled={!verified}
        onClick={() => { setNotice(''); setEditor({ kind: 'create', draftKind: 'AGENDA' }); }}>회의 문서 만들기</button>
      <button type="button" className="team-secondary" disabled={!verified}
        onClick={() => { setNotice(''); setEditor({ kind: 'create', draftKind: 'PRESENTATION' }); }}>발표자료 인터뷰</button>
    </div>}
    {canWrite && editor?.kind === 'create' && <NewDraftEditor {...access} kind={editor.draftKind} close={close}
      onSaved={draft => {
        setEditor({ kind: 'edit', draft });
        latest('작성자에게만 보이는 초안을 만들었어요.');
      }} />}
    {canWrite && editor?.kind === 'edit' && <EditDraftEditor key={editor.draft.id} {...access}
      initial={editor.draft} close={close} onChange={latest} />}
    {notice && <p className="team-message" role="status">{notice}</p>}
    <RequestError error={action.error} />
    <CatalogStatus catalog={catalog} empty="저장한 초안이나 공유된 문서가 없어요." />
    <ul className="meeting-preparations catalog-items">
      {catalog.data?.items.map(draft => {
        const own = draft.authorMembershipId === membershipId;
        return <li key={draft.id}>
          <details>
            <summary>{draft.title} · v{draft.version}</summary>
            <p className="team-meta">{draftLabel(draft)} · {draft.visibility === 'TEAM' ? '팀 공유' : '작성자만'}</p>
            <DraftReadOnly {...access} draft={draft} />
            <button type="button" className="team-text-button" disabled={!verified}
              onClick={() => {
                const sections = draft.blocks.map(block => block.title + '\n' + block.body);
                downloadText(templateFile(draft.title + ' v' + draft.version, [draft.title, ...sections].join('\n\n'), 'txt'));
              }}>저장된 제목과 본문 내려받기</button>
            <p className="team-meta">발표 노트와 출처 목록은 제외해요. 팀에 파일로 공유하려면 팀 파일에 올려 주세요.</p>
          </details>
          {own && <div className="team-actions">
            {canWrite && !editor && <button type="button" className="team-text-button" aria-label={draft.title + ' 초안 편집'}
              disabled={!verified || action.busy} onClick={() => {
                setNotice('');
                void action.run(async signal => {
                  const fresh = await getDraft(teamId, meetingId, draft.id, signal);
                  if (!signal.aborted) setEditor({ kind: 'edit', draft: fresh });
                });
              }}>초안 편집</button>}
            {draft.sharedVersion !== null && draft.sharedVersion !== draft.version && <SharedDraftPreview {...access} draft={draft} />}
          </div>}
        </li>;
      })}
    </ul>
    <CatalogMore catalog={catalog} />
  </section>;
}

function draftLabel(draft: Draft) {
  return purposes[draft.meetingPurpose] + ' · ' + (draft.role ? roles[draft.role] : '회의 문서');
}

function DraftReadOnly({ draft, teamId, meetingId, verified, checkSession }: DraftAccess & { draft: Draft }) {
  const action = useTeamAction(checkSession);
  const [templateBody, setTemplateBody] = useState<string | null>(null);
  const template = draft.template;
  return <div className="draft-readonly">
    {draft.blocks.map((block, index) => <section className="draft-block" key={index}>
      <h4>{draft.kind === 'PRESENTATION' ? (index + 1) + '장 · ' : ''}{block.title}</h4>
      <RichText text={block.body} />
      {block.speakerNotes && <details className="meeting-help">
        <summary>발표 노트</summary>
        <p className="meeting-summary">{block.speakerNotes}</p>
      </details>}
    </section>)}
    {(template || draft.sources.length > 0) && <div className="draft-sources">
      <h4>출처</h4>
      {template && <>
        <button className="team-text-button" type="button" disabled={!verified || action.busy} aria-expanded={templateBody !== null}
          onClick={() => {
            if (templateBody !== null) setTemplateBody(null);
            else void action.run(async signal => {
              const original = await getTemplateVersion(teamId, template.templateId, template.versionId, signal);
              if (!signal.aborted) setTemplateBody(original.body);
            });
          }}>{template.title} · v{template.number} {templateBody === null ? '양식 원문' : '닫기'}</button>
        {templateBody !== null && <p className="meeting-summary">{templateBody}</p>}
        <RequestError error={action.error} />
      </>}
      <ul className="meeting-preparations catalog-items">
        {draft.sources.map(source => <li key={source.kind + source.id}>
          {source.kind === 'MATERIAL' ? <div className="meeting-inline-actions">
            <a className="team-text-link" href={teamApiPath(teamId) + '/materials/' + encodeURIComponent(source.id) + '/open'}
              target="_blank" rel="noopener noreferrer">{source.title} 원문 열기</a>
            {source.meetingId !== meetingId && <a className="team-text-link" href={meetingPath(teamId, source.meetingId)}>출처 회차</a>}
          </div>
            : <><strong>{source.title} · v{source.version}</strong>{' '}
              <FileDownload id={source.id} name={source.title} label={source.title + ' v' + source.version}
                verified={verified} checkSession={checkSession} /></>}
        </li>)}
      </ul>
    </div>}
  </div>;
}

function SharedDraftPreview({ draft, ...access }: DraftAccess & { draft: Draft }) {
  const { teamId, meetingId, verified, checkSession } = access;
  const action = useTeamAction(checkSession);
  const [snapshot, setSnapshot] = useState<Draft | null>(null);
  return <>
    <button type="button" className="team-text-button" aria-expanded={!!snapshot} disabled={!verified || action.busy} onClick={() => {
      if (snapshot) setSnapshot(null);
      else void action.run(async signal => {
        const visible = await getDraft(teamId, meetingId, draft.id, signal, true);
        if (!signal.aborted) setSnapshot(visible);
      });
    }}>{snapshot ? '공유본 닫기' : '팀 공유본 보기'}</button>
    <RequestError error={action.error} />
    {snapshot && <div className="catalog-version">
      <strong>{snapshot.title} · 공유 v{snapshot.version}</strong>
      <DraftReadOnly {...access} draft={snapshot} />
    </div>}
  </>;
}

function NewDraftEditor({ kind, close, onSaved, ...access }: DraftAccess & {
  kind: DraftKind; close: () => void; onSaved: (draft: Draft) => void;
}) {
  const { teamId, meetingId, accountId, verified, checkSession } = access;
  const [purpose, setPurpose] = useState<DraftPurpose>('STUDY');
  const [title, setTitle] = useState('');
  const [interview, setInterview] = useState<Interview>({ role: 'FACILITATOR', topic: '', message: '', evidence: '' });
  const [selection, setSelection] = useState(emptySelection);
  const action = useTeamAction(checkSession);
  const pending = useRef<{ input: string; key: string } | null>(null);
  const purposeId = useId();

  return <form className="meeting-editor" aria-label={kind === 'AGENDA' ? '회의 문서 초안' : '발표자료 인터뷰'} onSubmit={event => {
    event.preventDefault();
    const input = {
      kind, title: kind === 'AGENDA' ? title.trim() : interview.topic.trim(), meetingPurpose: purpose,
      ...selection, interview: kind === 'PRESENTATION' ? interview : null,
    };
    const serialized = JSON.stringify(input);
    if (pending.current?.input !== serialized) pending.current = { input: serialized, key: crypto.randomUUID() };
    const { key } = pending.current;
    void action.run(async signal => {
      const saved = await createDraft(teamId, meetingId, accountId, input, key, signal);
      if (!signal.aborted) onSaved(saved);
    });
  }}>
    <fieldset className="meeting-plain meeting-fields" disabled={!verified || action.busy}>
      <div className="meeting-field">
        <label htmlFor={purposeId}>회차 목적</label>
        <select id={purposeId} value={purpose} onChange={event => setPurpose(event.target.value as DraftPurpose)}>
          {Object.entries(purposes).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select>
      </div>
      {kind === 'AGENDA' ? <label>회의 주제<input autoFocus required maxLength={120} value={title}
        onChange={event => setTitle(event.target.value)} /></label> : <InterviewEditor value={interview} change={setInterview} />}
      <MeetingDraftSources {...access} selection={selection} onChange={setSelection} disabled={!verified || action.busy} />
      <div className="team-actions">
        <button className="team-primary">{action.busy ? '저장 중' : '예시 초안 만들기'}</button>
        <button className="team-secondary" type="button" onClick={close}>닫기</button>
      </div>
    </fieldset>
    <RequestError error={action.error} />
  </form>;
}

type EditValues = { title: string; blocks: DraftBlock[]; interview: Interview | null; selection: DraftSelection };
function editValues(draft: Draft): EditValues {
  return {
    title: draft.title, blocks: draft.blocks, interview: draft.interview,
    selection: { templateVersionId: draft.templateVersionId, sourceFileIds: draft.sourceFileIds, sourceMaterialIds: draft.sourceMaterialIds },
  };
}

function EditDraftEditor({ initial, close, onChange, ...access }: DraftAccess & {
  initial: Draft; close: () => void; onChange: (message: string) => void;
}) {
  const { teamId, meetingId, accountId, verified, checkSession } = access;
  const action = useTeamAction(checkSession);
  const [basis, setBasis] = useState(initial);
  const [input, setInput] = useState(() => editValues(initial));
  const [conflict, setConflict] = useState(false);
  const [latest, setLatest] = useState<Draft | null>(null);
  const [review, setReview] = useState<'share' | 'rebuild' | null>(null);
  const pendingBuild = useRef<{ version: number; key: string } | null>(null);
  const titleId = useId();
  const dirty = JSON.stringify(input) !== JSON.stringify(editValues(basis));
  const enabled = verified && !action.busy;

  function change(fields: Partial<EditValues>) {
    setInput(previous => ({ ...previous, ...fields }));
    setReview(null);
  }

  function applyDraft(saved: Draft, message: string) {
    setBasis(saved);
    setInput(editValues(saved));
    setReview(null);
    onChange(message);
  }

  function run(callback: (signal: AbortSignal) => Promise<void>) {
    void action.run(async signal => {
      try {
        await callback(signal);
      } catch (error) {
        if (!signal.aborted && hasErrorStatus(error, 409)
          && error instanceof TeamApiError && error.code === 'VERSION_CONFLICT') {
          setConflict(true);
          setReview(null);
        }
        throw error;
      }
    });
  }

  return <div className="meeting-summary-block">
    <h3>{basis.kind === 'PRESENTATION' ? '발표 초안 편집' : '회의 문서 초안 편집'}</h3>
    <p className="team-meta">{draftLabel(basis)} · 편집 v{basis.version} · {basis.sharedVersion === null
      ? '작성자만' : '팀 공유본 v' + basis.sharedVersion}</p>
    <form className="meeting-editor" aria-label="초안 편집" onSubmit={event => {
      event.preventDefault();
      if (conflict) return;
      run(async signal => {
        const { title, blocks, interview, selection } = input;
        const updatedSources = JSON.stringify(selection) === JSON.stringify(editValues(basis).selection) ? {} : selection;
        const saved = await updateDraft(teamId, meetingId, accountId, basis.id,
          { title, blocks, interview, expectedVersion: basis.version, ...updatedSources }, signal);
        if (!signal.aborted) applyDraft(saved, '편집한 초안을 저장했어요.');
      });
    }}>
      <fieldset className="meeting-plain meeting-fields" disabled={!enabled}>
        <div className="meeting-field">
          <label htmlFor={titleId}>문서 제목</label>
          <input id={titleId} autoFocus required maxLength={120} value={input.title} onChange={event => change({ title: event.target.value })} />
        </div>
        {input.interview && <details className="meeting-help" onInvalid={event => { event.currentTarget.open = true; }}>
          <summary>인터뷰 답변 편집 · 작성자만</summary>
          <InterviewEditor value={input.interview} change={interview => change({ interview })} />
        </details>}
        <MeetingDraftSources {...access} selection={input.selection} previousTemplate={basis.template} previousSources={basis.sources}
          onChange={selection => change({ selection })} disabled={!enabled} />
        {input.blocks.map((block, index) => <BlockEditor key={index} index={index} block={block}
          presentation={basis.kind === 'PRESENTATION'} remove={input.blocks.length > 1 ? () => change({
            blocks: input.blocks.filter((_, position) => position !== index),
          }) : undefined} change={update => change({
            blocks: input.blocks.map((value, position) => position === index ? { ...value, ...update } : value),
          })} />)}
        <div className="team-actions">
          <button type="button" className="team-secondary" disabled={input.blocks.length >= 40}
            onClick={() => change({ blocks: [...input.blocks, { title: '', body: '', speakerNotes: null }] })}>
            {basis.kind === 'PRESENTATION' ? '슬라이드 추가' : '문단 추가'}
          </button>
        </div>
        <div className="team-actions">
          <button className="team-primary" disabled={!dirty || conflict}>초안 저장</button>
          <button type="button" className="team-secondary" disabled={dirty || conflict || basis.sharedVersion === basis.version}
            onClick={() => setReview(review === 'share' ? null : 'share')}>공유 미리보기</button>
          <button type="button" className="team-text-button" disabled={dirty || conflict}
            onClick={() => setReview(review === 'rebuild' ? null : 'rebuild')}>저장한 입력으로 다시 구성</button>
          <button type="button" className="team-text-button" onClick={close}>편집 닫기</button>
        </div>
      </fieldset>
    </form>
    <RequestError error={action.error} />
    {conflict && <div className="meeting-summary-block">
      <p role="status">다른 화면에서 초안이 바뀌었어요. 작성 중인 내용은 유지했어요.</p>
      {!latest && <button type="button" className="team-secondary" disabled={!enabled} onClick={() => run(async signal => {
        const current = await getDraft(teamId, meetingId, basis.id, signal);
        if (!signal.aborted) setLatest(current);
      })}>최신 초안 확인</button>}
      {latest && <>
        <details open>
          <summary>{latest.title} · 최신 v{latest.version}</summary>
          <DraftReadOnly {...access} draft={latest} />
        </details>
        <div className="team-actions">
          <button type="button" className="team-secondary" disabled={!enabled} onClick={() => {
            applyDraft(latest, '최신 초안을 열었어요.');
            setLatest(null);
            setConflict(false);
          }}>최신 내용으로 바꾸기</button>
          <button type="button" className="team-secondary" disabled={!enabled} onClick={() => {
            setBasis(latest);
            setLatest(null);
            setConflict(false);
          }}>내 입력으로 편집 계속</button>
        </div>
      </>}
    </div>}
    {review === 'share' && !dirty && !conflict && <section className="meeting-summary-block" aria-label="공유 미리보기">
      <h4>{basis.title} · v{basis.version} 공유 미리보기</h4>
      <DraftReadOnly {...access} draft={basis} />
      <p className="team-meta">현재 활성 팀 멤버가 이 버전을 볼 수 있어요.</p>
      <button type="button" className="team-primary" disabled={!enabled} onClick={() => run(async signal => {
        const approved = await shareDraft(teamId, meetingId, accountId, basis.id, basis.version, signal);
        if (signal.aborted) return;
        setBasis(previous => ({ ...previous, visibility: approved.visibility, sharedVersion: approved.sharedVersion }));
        setReview(null);
        onChange('검토한 버전을 팀에 공유했어요.');
      })}>이 버전 공유</button>
    </section>}
    {review === 'rebuild' && !dirty && !conflict && <div className="meeting-summary-block">
      <p>저장한 입력과 양식으로 새 버전을 만들어요. 편집한 문단과 슬라이드가 다시 구성돼요.</p>
      <button type="button" className="team-secondary" disabled={!enabled} onClick={() => run(async signal => {
        if (pendingBuild.current?.version !== basis.version) {
          pendingBuild.current = { version: basis.version, key: crypto.randomUUID() };
        }
        const saved = await rebuildDraft(teamId, meetingId, accountId, basis.id, basis.version, pendingBuild.current.key, signal);
        if (!signal.aborted) applyDraft(saved, '초안을 새 버전으로 구성했어요.');
      })}>새 예시 버전 만들기</button>
    </div>}
  </div>;
}

function InterviewEditor({ value, change }: { value: Interview; change: (value: Interview) => void }) {
  const id = useId();
  return <fieldset className="meeting-group meeting-fields">
    <legend>발표 인터뷰 답변</legend>
    <div className="meeting-field">
      <label htmlFor={id + '-role'}>발표 역할</label>
      <select id={id + '-role'} value={value.role} onChange={event => change({ ...value, role: event.target.value as DraftRole })}>
        {Object.entries(roles).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
      </select>
    </div>
    <label>발표 주제<input required maxLength={120} value={value.topic} onChange={event => change({ ...value, topic: event.target.value })} /></label>
    <div className="meeting-field">
      <label htmlFor={id + '-message'}>핵심 메시지</label>
      <textarea id={id + '-message'} required maxLength={1200} rows={3} value={value.message}
        onChange={event => change({ ...value, message: event.target.value })} />
    </div>
    <div className="meeting-field">
      <label htmlFor={id + '-evidence'}>근거 또는 사례</label>
      <textarea id={id + '-evidence'} required maxLength={2000} rows={3} value={value.evidence}
        onChange={event => change({ ...value, evidence: event.target.value })} />
    </div>
  </fieldset>;
}

function BlockEditor({ block, index, presentation, change, remove }: {
  block: DraftBlock; index: number; presentation: boolean; change: (block: Partial<DraftBlock>) => void;
  remove?: () => void;
}) {
  const id = useId();
  return <fieldset className="meeting-group meeting-fields">
    <legend>{presentation ? '슬라이드 ' : '문단 '}{index + 1}</legend>
    <label>제목<input required value={block.title} maxLength={120} onChange={event => change({ title: event.target.value })} /></label>
    <div className="meeting-field">
      <label htmlFor={id + '-body'}>본문</label>
      <textarea id={id + '-body'} required rows={3} maxLength={4000} value={block.body}
        onChange={event => change({ body: event.target.value })} />
    </div>
    {presentation && <div className="meeting-field">
      <label htmlFor={id + '-notes'}>발표 노트</label>
      <textarea id={id + '-notes'} rows={2} maxLength={2000} value={block.speakerNotes ?? ''}
        onChange={event => change({ speakerNotes: event.target.value || null })} />
    </div>}
    {remove && <div className="team-actions"><button type="button" className="team-text-button team-danger-text" onClick={remove}>
      {presentation ? '슬라이드 삭제' : '문단 삭제'}
    </button></div>}
  </fieldset>;
}
