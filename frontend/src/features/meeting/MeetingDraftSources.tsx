import { useCallback, useId, useState } from 'react';
import { CatalogMore, CatalogStatus } from './AttachmentPanel';
import { getAttachments, getLatestTeamFiles, getMeetingTemplates, getTemplates, searchHistory } from './catalogApi';
import { getMaterials } from './meetingApi';
import type { DraftSelection, DraftSource, DraftTemplate } from './meetingDraftApi';
import type { Material } from './meetingApi';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import { RequestError } from '../../shared/ui/RequestError';

function mergeById<T extends { id: string }>(first: T[], second: T[]) {
  return [...new Map([...first, ...second].map(item => [item.id, item])).values()];
}

export function MeetingDraftSources({ teamId, meetingId, linkedMaterials, selection, previousTemplate, previousSources = [], disabled,
    checkSession, onChange }: {
  teamId: string; meetingId: string; linkedMaterials: Material[]; selection: DraftSelection; previousTemplate?: DraftTemplate | null;
  previousSources?: DraftSource[];
  disabled: boolean; checkSession: () => void; onChange: (selection: DraftSelection) => void;
}) {
  const templateId = useId();
  const searchId = useId();
  const [lookup, setLookup] = useState('');
  const [keywords, setKeywords] = useState('');
  const readTemplates = useCallback((cursor: string | null, signal: AbortSignal) => getTemplates(teamId, cursor, signal), [teamId]);
  const readLinked = useCallback((cursor: string | null, signal: AbortSignal) =>
    getMeetingTemplates(teamId, meetingId, cursor, signal), [teamId, meetingId]);
  const readMeetingFiles = useCallback((cursor: string | null, signal: AbortSignal) =>
    getAttachments(meetingId, cursor, signal), [meetingId]);
  const readTeamFiles = useCallback((cursor: string | null, signal: AbortSignal) => getLatestTeamFiles(teamId, cursor, signal), [teamId]);
  const readMaterials = useCallback((signal: AbortSignal) => getMaterials(teamId, signal), [teamId]);
  const readSearch = useCallback((cursor: string | null, signal: AbortSignal) => searchHistory(teamId, keywords, '', cursor, signal),
    [teamId, keywords]);
  const templates = useCatalog(readTemplates, true, checkSession);
  const linked = useCatalog(readLinked, true, checkSession);
  const meetingFiles = useCatalog(readMeetingFiles, true, checkSession);
  const teamFiles = useCatalog(readTeamFiles, true, checkSession);
  const materials = useTeamQuery(readMaterials, true, checkSession, true);
  const search = useCatalog(readSearch, !!keywords, checkSession);
  const found = keywords && search.data ? search.data.items : [];
  const materialList = mergeById(
    mergeById(linkedMaterials, materials.result.kind === 'ready' && !materials.result.refreshFailure
      ? materials.result.data.items : []).map(item => ({ id: item.id, title: item.title })),
    [...previousSources.filter(item => item.kind === 'MATERIAL'), ...found.filter(item => item.source === 'LINK')],
  );

  const templateOptions = mergeById(
    linked.data?.items.map(item => ({ id: item.version.id, title: item.version.title, version: item.version.number })) ?? [],
    templates.data?.items.map(item => ({ id: item.latestVersionId, title: item.title, version: item.version })) ?? [],
  );
  if (previousTemplate && !templateOptions.some(item => item.id === previousTemplate.versionId)) {
    templateOptions.push({ id: previousTemplate.versionId, title: previousTemplate.title, version: previousTemplate.number });
  }
  const files = mergeById(
    mergeById(meetingFiles.data?.items ?? [], teamFiles.data?.items ?? [])
      .map(item => ({ id: item.id, title: item.name, version: item.version })),
    [...previousSources.filter(item => item.kind === 'FILE'), ...found.filter(item => item.source === 'FILE')]
      .flatMap(item => item.version === null ? [] : [{ id: item.id, title: item.title, version: item.version }]),
  );
  const count = selection.sourceMaterialIds.length + selection.sourceFileIds.length;
  const missingMaterials = selection.sourceMaterialIds.filter(id => !materialList.some(item => item.id === id));
  const missingFiles = selection.sourceFileIds.filter(id => !files.some(item => item.id === id));

  function toggle(field: 'sourceMaterialIds' | 'sourceFileIds', id: string) {
    const ids = selection[field];
    onChange({ ...selection, [field]: ids.includes(id) ? ids.filter(value => value !== id) : [...ids, id] });
  }

  const materialError = materials.result.kind === 'error' ? materials.result.error
    : materials.result.kind === 'ready' ? materials.result.refreshFailure?.error : null;
  const waitingFiles = meetingFiles.checking || teamFiles.checking;

  return <fieldset className="meeting-group meeting-fields" disabled={disabled}>
    <legend>참고 자료</legend>
    <div className="meeting-field">
      <label htmlFor={templateId}>참고 양식</label>
      <select id={templateId} value={selection.templateVersionId ?? ''}
        onChange={event => onChange({ ...selection, templateVersionId: event.target.value || null })}>
        <option value="">양식 선택 안 함</option>
        {templateOptions.map(item => <option key={item.id} value={item.id}>{item.title} · v{item.version}</option>)}
      </select>
      <p className="team-meta">여기서는 양식을 출처로 연결해요. 원문에 바로 작성하려면 양식 탭의 ‘이 양식으로 작성’을 선택하세요.</p>
      <div className="meeting-inline-actions">
        {linked.data?.nextCursor && <button type="button" className="team-text-button" onClick={linked.loadMore}>회차 양식 더 보기</button>}
        {templates.data?.nextCursor && <button type="button" className="team-text-button" onClick={templates.loadMore}>팀 양식 더 보기</button>}
      </div>
      {(templates.error != null || linked.error != null) && <div>
        <RequestError error={templates.error ?? linked.error} />
        <button type="button" className="team-text-button" onClick={() => { templates.reload(); linked.reload(); }}>양식 다시 불러오기</button>
      </div>}
    </div>
    <details open={count > 0 || undefined}>
      <summary>원문 링크와 파일 선택 · {count}/30</summary>
      <div className="meeting-field">
        <label htmlFor={searchId}>팀 자료에서 더 찾기</label>
        <div className="meeting-inline-actions">
          <input type="search" id={searchId} maxLength={100} value={lookup} onChange={event => setLookup(event.target.value)}
            onKeyDown={event => {
              if (event.key === 'Enter') {
                event.preventDefault();
                setKeywords(lookup.trim());
              }
            }} />
          <button type="button" className="team-secondary" onClick={() => setKeywords(lookup.trim())}>참고 자료 검색</button>
        </div>
      </div>
      {keywords && <CatalogStatus catalog={search} empty="검색 조건에 맞는 자료가 없어요." />}
      <ul className="meeting-preparations catalog-items">
        {materialList.map(item => <li key={'material-' + item.id}>
          <label className="meeting-check">
            <input type="checkbox" checked={selection.sourceMaterialIds.includes(item.id)}
              disabled={count >= 30 && !selection.sourceMaterialIds.includes(item.id)}
              onChange={() => toggle('sourceMaterialIds', item.id)} />{item.title}
          </label>
        </li>)}
        {files.map(item => <li key={'file-' + item.id}>
          <label className="meeting-check">
            <input type="checkbox" checked={selection.sourceFileIds.includes(item.id)}
              disabled={count >= 30 && !selection.sourceFileIds.includes(item.id)}
              onChange={() => toggle('sourceFileIds', item.id)} />{item.title} · v{item.version}
          </label>
        </li>)}
      </ul>
      {!materials.checking && !waitingFiles && !materialList.length && !files.length && <p>선택할 원문이나 파일이 없어요.</p>}
      {materialError != null && <>
        <RequestError error={materialError} />
        <button type="button" className="team-text-button" onClick={materials.reload}>원문 다시 불러오기</button>
      </>}
      {meetingFiles.error != null && <CatalogStatus catalog={meetingFiles} empty="" />}
      {teamFiles.error != null && <CatalogStatus catalog={teamFiles} empty="" />}
      <CatalogMore catalog={meetingFiles} />
      <CatalogMore catalog={teamFiles} />
      {keywords && <CatalogMore catalog={search} />}
      {!materials.checking && !waitingFiles && (missingMaterials.length > 0 || missingFiles.length > 0) && <div className="team-actions">
        <p>현재 목록에서 찾을 수 없는 기존 출처가 있어요.</p>
        <button type="button" className="team-secondary" onClick={() => onChange({
          ...selection,
          sourceMaterialIds: selection.sourceMaterialIds.filter(id => !missingMaterials.includes(id)),
          sourceFileIds: selection.sourceFileIds.filter(id => !missingFiles.includes(id)),
        })}>목록에 없는 출처 해제</button>
      </div>}
    </details>
  </fieldset>;
}
