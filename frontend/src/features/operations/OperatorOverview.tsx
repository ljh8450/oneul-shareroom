import { useCallback, useEffect, useState } from 'react';
import { readTeamJson, TeamApiError } from '../../shared/api/http';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import { RequestError } from '../../shared/ui/RequestError';
import { SeoulDate } from '../../shared/ui/SeoulDate';

type Queue = { count: number; oldestAt?: string; oldestId?: string };
type Overview = {
  viewerId: string;
  asOf: string;
  unanswered?: Queue;
  failedDeliveries?: Queue;
  activeIncidents?: Queue;
  ai?: { failed: number; limited: number; day: string; calls: number; dailyLimit: number;
    usageSource: 'INTERNAL_CALL_LEDGER'; costStatus: 'NOT_CONNECTED' };
};
export type OverviewDestination = 'tickets' | 'runs' | 'usage' | 'incidents';

const freshFor = 60_000;

function elapsed(from: string, until: string) {
  const minutes = Math.max(0, Math.floor((Date.parse(until) - Date.parse(from)) / 60_000));
  if (minutes >= 1440) return `${Math.floor(minutes / 1440)}일 ${Math.floor(minutes / 60) % 24}시간`;
  if (minutes >= 60) return `${Math.floor(minutes / 60)}시간 ${minutes % 60}분`;
  return minutes ? `${minutes}분` : '1분 미만';
}

function QueueCard({ label, queue, empty, ageLabel, asOf, listLabel, detailLabel, open }: {
  label: string; queue: Queue; empty: string; ageLabel: string; asOf: string; listLabel: string;
  detailLabel: string; open: (id?: string) => void;
}) {
  return <section className="team-card operations-overview-card" aria-label={label}>
    <h3>{label}</h3>
    <p className="operations-count">{queue.count.toLocaleString('ko-KR')}건</p>
    {queue.oldestAt ? <p className="team-meta">{ageLabel} {elapsed(queue.oldestAt, asOf)}</p> : <p className="team-meta">{empty}</p>}
    <div className="team-actions">
      {queue.oldestId && <button type="button" className="team-secondary"
        onClick={() => open(queue.oldestId)}>{detailLabel}</button>}
      <button type="button" className="team-text-button" onClick={() => open()}>{listLabel}</button>
    </div>
  </section>;
}

export function OperatorOverview({ accountId, active, checkSession, permitted, aiUsage, incidentAccess, open }: {
  accountId: string; active: boolean; checkSession: () => void; permitted: boolean; aiUsage: boolean;
  incidentAccess: boolean; open: (tab: OverviewDestination, id?: string) => void;
}) {
  const readOverview = useCallback(async (signal: AbortSignal) => {
    const requestedAt = Date.now();
    const data = await readTeamJson<Overview>('/api/operator/overview',
      AbortSignal.any([signal, AbortSignal.timeout(10_000)]));
    if (data.viewerId !== accountId) throw new TeamApiError(401, 'AUTH_REQUIRED');
    return { data, requestedAt };
  }, [accountId]);
  const query = useTeamQuery(readOverview, active, checkSession);
  const snapshot = query.result.kind === 'ready' ? query.result.data : null;
  const [expiredRequest, setExpiredRequest] = useState<number>();
  const requestedAt = snapshot?.requestedAt;
  useEffect(() => {
    if (requestedAt === undefined) return;
    const timer = window.setTimeout(() => setExpiredRequest(requestedAt),
      Math.max(0, requestedAt + freshFor - Date.now()));
    return () => window.clearTimeout(timer);
  }, [requestedAt]);
  const expired = requestedAt !== undefined && requestedAt === expiredRequest;
  const data = active && !query.checking && !expired ? snapshot?.data : null;

  return <section className="catalog-panel" aria-label="운영 요약">
    <div className="notice-heading">
      <h2>조치가 필요한 항목</h2>
      <button type="button" className="team-text-button" onClick={query.reload}
        disabled={query.checking || !active}>요약 새로고침</button>
    </div>
    {query.checking && <p role="status">운영 요약을 불러오고 있어요.</p>}
    {query.result.kind === 'error' && <RequestError error={query.result.error} />}
    {expired && !query.checking && <p role="status">집계 후 1분이 지났어요. 최신 항목을 보려면 새로고침해 주세요.</p>}
    {data && <>
      <p className="team-meta">집계 시각 <SeoulDate value={data.asOf} /></p>
      <div className="operations-overview-grid">
        {permitted && data.unanswered && <QueueCard label="미답변 문의" queue={data.unanswered} empty="답변을 기다리는 문의가 없어요."
          ageLabel="최장 대기" asOf={data.asOf} listLabel="문의함 열기" detailLabel="가장 오래된 문의 열기"
          open={id => open('tickets', id)} />}
        {permitted && data.failedDeliveries && <QueueCard label="발송 실패" queue={data.failedDeliveries} empty="실패 상태의 발송이 없어요."
          ageLabel="예약 후 최장 지연" asOf={data.asOf} listLabel="발송 작업 목록 열기" detailLabel="가장 오래된 발송 실패 열기"
          open={id => open('runs', id)} />}
        {incidentAccess && data.activeIncidents && <QueueCard label="진행 중 장애" queue={data.activeIncidents} empty="진행 중인 장애가 없어요."
          ageLabel="가장 오래된 장애" asOf={data.asOf} listLabel="장애 목록 열기" detailLabel="가장 오래된 장애 열기"
          open={id => open('incidents', id)} />}
        {aiUsage && data.ai && <section className="team-card operations-overview-card" aria-label="AI 실패와 한도">
          <h3>AI 실패와 한도</h3>
          <p className="operations-count">실패 {data.ai.failed.toLocaleString('ko-KR')}건 · 한도 도달 {data.ai.limited.toLocaleString('ko-KR')}건</p>
          <p className="team-meta">보관 중인 실패 작업 · {data.ai.day} 호출 {data.ai.calls}/{data.ai.dailyLimit}회</p>
          <p className="team-meta">호출 수 출처 · 내부 호출 원장</p>
          <p className="team-meta">공급자 비용 · 결제 데이터 미연결</p>
          <button type="button" className="team-text-button" onClick={() => open('usage')}>AI 호출 통계 열기</button>
        </section>}
      </div>
    </>}
  </section>;
}
