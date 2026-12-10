import { useCallback, useId, useState } from 'react';
import { CatalogMore, CatalogStatus, FileDownload } from './AttachmentPanel';
import { getTemplateVersion, searchHistory } from './catalogApi';
import type { HistoryHit, HistoryKind, TemplateVersion } from './catalogApi';
import { RequestError } from '../../shared/ui/RequestError';
import { meetingPath } from '../../teamEntry';
import { useCatalog } from '../../shared/api/useCatalog';
import { useTeamAction } from '../../shared/api/useTeamRequests';

const categories: Record<HistoryKind, string> = { MEETING: '회차', MATERIAL: '자료', DECISION: '결정', TEMPLATE: '양식' };
type Criteria = { title: string; kind: HistoryKind | '' };
type Access = { teamId: string; verified: boolean; checkSession: () => void };

export function TeamHistory({ teamId, verified, checkSession }: Access) {
  const [title, setTitle] = useState('');
  const [kind, setKind] = useState<HistoryKind | ''>('');
  const [criteria, setCriteria] = useState<(Criteria & { revision: number }) | null>(null);
  const kindId = useId();

  return <section className="team-card catalog-panel" aria-label="팀 자료 검색">
    <h2>팀 자료 검색</h2>
    <form className="meeting-editor meeting-fields" onSubmit={event => {
      event.preventDefault();
      setCriteria(previous => ({ title: title.trim(), kind, revision: (previous?.revision ?? 0) + 1 }));
    }}>
      <label>검색어<input type="search" value={title} maxLength={100} onChange={event => setTitle(event.target.value)} /></label>
      <div className="meeting-field">
        <label htmlFor={kindId}>자료 분류</label>
        <select id={kindId} value={kind} onChange={event => setKind(event.target.value as HistoryKind | '')}>
          <option value="">전체</option>
          {Object.entries(categories).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select>
      </div>
      <div className="team-actions"><button className="team-primary" disabled={!verified}>검색</button></div>
    </form>
    {criteria && <Results key={criteria.revision} teamId={teamId} criteria={criteria} verified={verified} checkSession={checkSession} />}
  </section>;
}

function Results({ teamId, criteria, verified, checkSession }: Access & { criteria: Criteria }) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) =>
    searchHistory(teamId, criteria.title, criteria.kind, cursor, signal), [teamId, criteria.title, criteria.kind]);
  const catalog = useCatalog(read, true, checkSession);

  return <div className="meeting-summary-block">
    <h3>검색 결과</h3>
    <CatalogStatus catalog={catalog} empty="검색 조건에 맞는 자료가 없어요." />
    <ul className="meeting-preparations catalog-items">
      {catalog.data?.items.map(item => <li key={item.kind + item.id}>
        <p className="team-meta">{categories[item.kind]}</p>
        <strong>{item.title}{item.version && item.source !== 'MINUTES' ? ' · v' + item.version : ''}</strong>
        {item.snippet && item.source !== 'TEMPLATE' && <p className="meeting-summary">{item.snippet}</p>}
        <div className="team-actions">
          {item.source === 'FILE' && <FileDownload id={item.id} name={item.title} label={item.title + ' v' + item.version}
            verified={verified} checkSession={checkSession} />}
          {item.meetingId && <a className="team-text-link" href={meetingPath(teamId, item.meetingId)}>
            {item.source === 'MEETING' ? '회차 열기' : '원본 회차 열기'}
          </a>}
          {item.source === 'TEMPLATE' && <TemplateResult teamId={teamId} item={item} verified={verified} checkSession={checkSession} />}
        </div>
      </li>)}
    </ul>
    <CatalogMore catalog={catalog} />
  </div>;
}

function TemplateResult({ teamId, item, verified, checkSession }: Access & { item: HistoryHit }) {
  const [original, setOriginal] = useState<TemplateVersion | null>(null);
  const action = useTeamAction(checkSession);
  const { templateId } = item;
  return <>
    <button className="team-text-button" type="button" disabled={!verified || action.busy} onClick={() => {
      if (original) setOriginal(null);
      else if (templateId) void action.run(async signal => {
        const value = await getTemplateVersion(teamId, templateId, item.id, signal);
        if (!signal.aborted) setOriginal(value);
      });
    }} aria-expanded={!!original}>{original ? '원문 닫기' : '양식 원문 열기'}</button>
    {original && <div className="catalog-version"><p className="meeting-summary">{original.body}</p></div>}
    <RequestError error={action.error} />
  </>;
}
