import { useCallback } from 'react';
import { CatalogMore, CatalogStatus } from '../meeting/AttachmentPanel';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { getAudit, plans } from './entitlementApi';
import type { TeamEntitlement } from './entitlementApi';
import { meetingPath } from '../../teamEntry';
import { useCatalog } from '../../shared/api/useCatalog';

export const planFeatures = {
  searchEnabled: '자료 검색',
  versionHistoryEnabled: '양식·파일 이전 버전',
  auditHistoryEnabled: '팀 변경 이력',
  metricsEnabled: '사용 지표 수집',
} as const;
export const featureKeys = Object.keys(planFeatures) as (keyof typeof planFeatures)[];
const changeLabels: Record<string, string> = {
  NAME_CHANGED: '팀 이름 변경', LEADER_TRANSFERRED: '팀장 위임', SCHEDULE_CONFIRMED: '일정 확정',
  SCHEDULE_CHANGED: '일정 변경', MEETING_FINALIZED: '회차 마무리', MEETING_CANCELED: '회차 취소',
  MINUTES_PUBLISHED: '회의록 게시', NOTICE_CREATED: '공지 생성', NOTICE_CANCELED: '공지 취소',
};

export function EntitlementSummary({ access }: { access: TeamEntitlement }) {
  return <dl className="support-diagnostics">
    <div><dt>현재 이용 범위</dt><dd>{plans[access.plan]}
      {access.expired && ' · ' + plans[access.configuredPlan] + ' 이용 기간 만료'}</dd></div>
    <div><dt>이용 기간</dt><dd>{access.validUntil ? <SeoulDate value={access.validUntil} /> : '만료일 없음'}</dd></div>
    <div><dt>마무리·취소 회차</dt><dd>{access.historyDepth === null ? '전체' : '최근 ' + access.historyDepth + '개'}</dd></div>
    {featureKeys.map(key => <div key={key}><dt>{planFeatures[key]}</dt><dd>{access[key] ? '사용' : '사용 안 함'}</dd></div>)}
  </dl>;
}

export function TeamAudit({ teamId, active, checkSession }: { teamId: string; active: boolean; checkSession: () => void }) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) => getAudit(teamId, cursor, signal), [teamId]);
  const catalog = useCatalog(read, active, checkSession);
  return <section className="team-card">
    <h2>팀 변경 이력</h2>
    <CatalogStatus catalog={catalog} empty="기록된 변경이 없어요." />
    <ul className="catalog-items meeting-preparations">
      {catalog.data?.items.map(item => <li key={item.id}>
        <strong>{item.after ? '이용 범위 변경 · ' + plans[item.after.plan]
          : changeLabels[item.kind]}</strong>
        <p className="team-meta">{item.actorName && item.actorName + ' · '}<SeoulDate value={item.occurredAt} /></p>
        {item.newName && <p className="team-meta">{item.previousName} → {item.newName}</p>}
        {item.meetingId && <a className="team-text-link" href={meetingPath(teamId, item.meetingId)}>관련 회차 열기</a>}
        {item.after && <EntitlementSummary access={{ ...item.after, teamId, expired: false, configuredPlan: item.after.plan }} />}
      </li>)}
    </ul>
    <CatalogMore catalog={catalog} />
  </section>;
}
