import { useCallback, useRef } from 'react';
import { RequestError } from '../../shared/ui/RequestError';
import { readTeamJson, write } from '../../shared/api/http';
import { teamApiPath } from '../team/teamApi';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

const states = { NONE: '구독 없음', PENDING: '결제 대기', ACTIVE: '구독 중', PAST_DUE: '결제 실패', CANCELED: '구독 취소' };
const eventNames: Record<string, string> = {
  'invoice.paid': '월 이용료 결제 승인', 'invoice.payment_failed': '월 이용료 결제 실패',
  'customer.subscription.deleted': '구독 취소', 'customer.subscription.updated': '구독 일정 변경',
  'checkout.session.expired': '결제 기한 만료',
};
type Billing = {
  status: keyof typeof states; paidUntil: string | null; amountKrw: number | null; cancelAt: string | null; portalAvailable: boolean;
  history: { eventId: string; kind: string; occurredAt: string; outcome: string }[];
};
type Plan = { key: string; name: string; amountMinor: number; currency: string; testMode: boolean };
const deadline = new Intl.DateTimeFormat('ko-KR', {
  dateStyle: 'long', timeStyle: 'short', timeZone: 'Asia/Seoul',
});
const date = (value: string) => new Date(value).toLocaleDateString('ko-KR', { timeZone: 'Asia/Seoul' });

export function TeamBillingPanel({ teamId, accountId, checkSession, refreshAccess }: {
  teamId: string; accountId: string; checkSession: () => void; refreshAccess: () => void;
}) {
  const path = teamApiPath(teamId) + '/billing';
  const read = useCallback((signal: AbortSignal) => Promise.all([
    readTeamJson<Billing>(path, signal), readTeamJson<{ items: Plan[] }>('/api/billing/plans', signal),
  ]), [path]);
  const query = useTeamQuery(read, true, checkSession);
  const action = useTeamAction(checkSession);
  const key = useRef<string | null>(null);
  const refresh = () => { query.reload(); refreshAccess(); };
  const open = (plan?: Plan) => void action.run(async signal => {
    key.current ??= crypto.randomUUID();
    const result = await write(path + (plan ? '/checkout' : '/portal'), accountId, signal, plan ? {
      method: 'POST', headers: { 'Idempotency-Key': key.current }, body: JSON.stringify({ planKey: plan.key }),
    } : { method: 'POST' });
    const destination = await result.json() as { url: string };
    if (!signal.aborted) {
      key.current = null;
      window.location.assign(destination.url);
    }
  });
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const status = data?.[0];
  const plan = data?.[1].items[0];
  const offered = status?.status === 'NONE' || status?.status === 'CANCELED';
  const monthlyAmount = offered ? plan?.amountMinor : status?.amountKrw;
  return <section className="team-card" aria-label="팀 구독">
    <h2>팀 구독</h2>
    {query.result.kind === 'error' && <RequestError error={query.result.error} />}
    {status && <>
      <p><strong>{states[status.status]}</strong></p>
      {status.status === 'PAST_DUE' && <p>최근 결제가 실패했어요. {status.portalAvailable
        ? '결제 관리·취소에서 결제 수단을 확인한 뒤 구독 상태를 새로고침해 주세요.'
        : '구독 상태를 새로고침한 뒤 문제가 계속되면 운영자에게 문의해 주세요.'}</p>}
      {status.status === 'CANCELED' && <p>자동 갱신이 중단됐어요.{status.paidUntil && ' 이미 결제한 기간은 취소 후에도 유지돼요.'}</p>}
      {status.paidUntil && <p>결제된 이용 기간 종료 <time dateTime={status.paidUntil}>
        {deadline.format(new Date(status.paidUntil))}</time> (한국 시간)</p>}
      {status.status === 'CANCELED' && status.paidUntil && plan && <p>새 구독은 결제 즉시 시작돼요. 기존 이용 기간과 겹치지 않게 종료 시각을 확인해 주세요.</p>}
      {status.cancelAt && <p>{status.status === 'CANCELED' ? '취소일' : '취소 예정일'} {date(status.cancelAt)}</p>}
      {monthlyAmount != null && <p>팀 월간 · 월 {new Intl.NumberFormat('ko-KR', { style: 'currency', currency: 'KRW' }).format(monthlyAmount)}
        {' · 전체 회차, 자료 검색, 버전 및 변경 이력'}</p>}
      {plan && ['NONE', 'CANCELED', 'PENDING'].includes(status.status) &&
        <button className="team-primary" disabled={action.busy || query.checking} onClick={() => open(plan)}>
          {status.status === 'PENDING' ? '결제 이어가기' : plan.testMode ? '테스트 결제 시작' : '결제 시작'}</button>}
      {!plan && <p className="team-meta">현재 신청할 수 있는 구독 플랜이 없어요.</p>}
      {status.portalAvailable && <button className="team-secondary" disabled={action.busy || query.checking}
        onClick={() => open()}>결제 관리·취소</button>}
      {status.history.length > 0 && <details><summary>최근 결제 이력</summary><ul>
        {status.history.map(item => <li key={item.eventId}>{date(item.occurredAt)} · {eventNames[item.kind] ?? item.kind}
          {item.outcome === 'IGNORED' && ' · 상태 변경 없음'}</li>)}
      </ul></details>}
    </>}
    {action.error != null && <RequestError error={action.error} />}
    <button className="team-secondary" disabled={query.checking || action.busy} onClick={refresh}>구독 상태 새로고침</button>
  </section>;
}
