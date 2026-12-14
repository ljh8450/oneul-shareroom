import { useCallback, useId, useRef, useState } from 'react';
import { OperatorOverview } from './OperatorOverview';
import type { OverviewDestination } from './OperatorOverview';
import { ServiceRoles } from './ServiceOperations';
import { AiUsagePanel } from '../ai/AiUsagePanel';
import { CatalogMore, CatalogStatus } from '../meeting/AttachmentPanel';
import { EntitlementOperations } from '../entitlement/EntitlementOperations';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { PageHeading } from '../../shared/ui/PageHeading';
import { IncidentConsole, TicketIncidentPanel } from '../../IncidentConsole';
import { TicketDetails } from '../support/SupportPage';
import { getOperatorTicket, getRun, getTimeline, listOperatorTickets, listRuns, replyTicket, requestReview, retryDelivery,
  retryRun, reviewReasons, runStates, ticketStates } from '../support/supportApi';
import type { Delivery, ReviewReason } from '../support/supportApi';
import { useCatalog } from '../../shared/api/useCatalog';
import { useSupportAction } from '../support/useSupportAction';
import { useTeamQuery } from '../../shared/api/useTeamRequests';

const events: Record<string, string> = {
  MEETING_UPDATED: '회차 변경', MEETING_CANCELED: '회차 취소', DELIVERY_QUEUED: '발송 예약',
  MEETING_SNAPSHOT: '기존 회차 상태', DELIVERY_SNAPSHOT: '기존 발송 상태',
  DELIVERY_CANCELED: '발송 취소', DELIVERY_ATTEMPTED: '발송 처리', OPERATOR_ACTION: '운영 조치',
  DELIVERY_REQUEUED: '발송 재예약', REVIEW_REQUESTED: '팀장 확인 요청', REVIEW_RESOLVED: '팀장 확인 완료',
  TICKET_VIEWED: '문의 열람', TIMELINE_VIEWED: '타임라인 열람', REPLIED: '답변 저장', CLOSED: '문의 완료',
  PENDING: '발송 대기', SENDING: '발송 중', ACCEPTED: '공급자 접수', FAILED: '실패', EXPIRED: '만료',
  CANCELED: '취소', UNKNOWN: '응답 미확인', UNSCHEDULED: '일정 미정', SCHEDULED: '예정', COMPLETED: '마무리 완료',
};
const jobKinds: Record<string, string> = { MEETING_REMINDER: '회차 알림', NOTICE: '팀 공지', ABSENT_MINUTES: '불참 안내' };
const eventLabel = (value: string) => events[value] ?? value;
type Props = { accountId: string; active: boolean; checkSession: () => void };
type SelectableProps = Props & { initialSelection?: string };

function Filter({ label, value, choices, change }: {
  label: string; value: string; choices: Record<string, string>; change: (value: string) => void;
}) {
  const id = useId();
  return <div className="meeting-fields support-filter"><label htmlFor={id}>{label}</label>
    <select id={id} value={value} onChange={event => change(event.target.value)}>
      <option value="">전체</option>{Object.entries(choices).map(([key, label]) => <option value={key} key={key}>{label}</option>)}
    </select></div>;
}

function DeliveryDetails({ delivery }: { delivery: Delivery }) {
  return <dl className="support-diagnostics">
    <div><dt>발송 상태</dt><dd>{eventLabel(delivery.state)} · {delivery.attempts}회 시도</dd></div>
    <div><dt>예약 시각</dt><dd><SeoulDate value={delivery.dueAt} /></dd></div>
    <div><dt>기기 구독</dt><dd>{delivery.subscriptionState === 'ACTIVE' ? '활성' : '해제'}</dd></div>
    <div><dt>공급자 접수</dt><dd>{delivery.acceptedAt ? <SeoulDate value={delivery.acceptedAt} /> : '접수 기록 없음'}</dd></div>
    <div><dt>단말 표시</dt><dd>{delivery.deviceDisplayState === 'CONFIRMED' ? '확인' : '확인되지 않음'}</dd></div>
    {delivery.lastErrorCode && <div><dt>발송 오류</dt><dd>{delivery.lastErrorCode}</dd></div>}
  </dl>;
}

function OperatorTickets(props: SelectableProps) {
  const [filter, setFilter] = useState('');
  const [selected, setSelected] = useState<string | null>(props.initialSelection ?? null);
  const read = useCallback((cursor: string | null, signal: AbortSignal) => listOperatorTickets(filter, cursor, signal), [filter]);
  const catalog = useCatalog(read, props.active, props.checkSession);
  const detail = selected && <OperatorTicket key={selected} {...props} id={selected} onReply={catalog.reload} />;
  return <>
    {props.initialSelection && detail}
    <section className="team-card catalog-panel" aria-label="운영 문의함">
      <h2>문의함</h2>
      <Filter label="문의 상태" value={filter} choices={ticketStates} change={value => { setFilter(value); setSelected(null); }} />
      <CatalogStatus catalog={catalog} empty="이 상태의 문의가 없어요." />
      <ul className="meeting-preparations catalog-items">
        {catalog.data?.items.map(ticket => <li className="notice-heading" key={ticket.id}>
          <div><strong>{ticket.title}</strong><p className="team-meta">{ticketStates[ticket.status]} · <SeoulDate value={ticket.createdAt} /></p></div>
          <button className="team-secondary" type="button" aria-pressed={selected === ticket.id}
            onClick={() => setSelected(ticket.id)}>문의 열기</button>
        </li>)}
      </ul>
      <CatalogMore catalog={catalog} />
    </section>
    {!props.initialSelection && detail}
  </>;
}

function OperatorTicket({ id, onReply, accountId, active, checkSession }: Props & { id: string; onReply: () => void }) {
  const read = useCallback(async (signal: AbortSignal) => {
    const ticket = await getOperatorTicket(id, signal);
    const timeline = ticket.teamId ? await getTimeline(id, signal) : { deliveries: [], items: [] };
    return { ticket, timeline };
  }, [id]);
  const query = useTeamQuery(read, active, checkSession, true);
  const action = useSupportAction(checkSession);
  const [body, setBody] = useState('');
  const [close, setClose] = useState(false);
  const [notice, setNotice] = useState('');
  const bodyId = useId();
  const result = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  const enabled = active && !query.checking && !action.busy;
  return <section className="team-card catalog-panel" aria-label="문의 상세">
    <h2>{result?.ticket.title ?? '문의 상세'}</h2>
    {!result && query.checking && <p role="status">문의와 발송 이력을 확인하고 있어요.</p>}
    <RequestError error={query.result.kind === 'error' ? query.result.error : query.result.kind === 'ready'
      ? query.result.refreshFailure?.error : null} />
    {result && <>
      <TicketDetails ticket={result.ticket} />
      {result.ticket.teamId && <><TicketIncidentPanel id={id} accountId={accountId} active={active} checkSession={checkSession} />
      <section aria-label="발송 이력">
        <h3>발송 이력</h3>
        {result.timeline.deliveries.length ? <ul className="meeting-preparations catalog-items">
          {result.timeline.deliveries.map(delivery => <li key={delivery.id}>
            <DeliveryDetails delivery={delivery} />
            {delivery.retryable && result.ticket.status !== 'CLOSED' && <button type="button" className="team-secondary"
              disabled={!enabled} onClick={() => void action.submit(['retry', delivery.id], async (key, signal) => {
                await retryDelivery(id, delivery.id, accountId, key, signal);
                if (signal.aborted) return;
                setNotice('실패한 발송을 다시 예약했어요.');
                query.reload();
              })}>실패 발송 재시도</button>}
          </li>)}
        </ul> : <p>이 문의의 발송 기록이 없어요.</p>}
      </section>
      <section aria-label="문의 타임라인">
        <h3>타임라인</h3>
        <ul className="meeting-preparations catalog-items">
          {result.timeline.items.map((entry, index) => <li key={entry.at + '-' + index}>
            <strong>{eventLabel(entry.type)}{entry.reasonCode ? ' · ' + eventLabel(entry.reasonCode) : ''}</strong>
            {entry.scheduleRevision !== null && <p className="team-meta">일정 버전 {entry.scheduleRevision} · {entry.startsAt
              ? <SeoulDate value={entry.startsAt} /> : '미정'}</p>}
            <p className="team-meta">{entry.actorName && `${entry.actorName} · `}<SeoulDate value={entry.at} /></p>
          </li>)}
        </ul>
      </section></>}
      {result.ticket.status !== 'CLOSED' && <form className="meeting-editor" onSubmit={event => {
        event.preventDefault();
        if (!body.trim()) return;
        void action.submit(['reply', body.trim(), close], async (key, signal) => {
          const ticket = await replyTicket(id, accountId, body.trim(), close, key, signal);
          if (signal.aborted) return;
          query.update(previous => ({ ...previous, ticket }));
          query.reload();
          onReply();
          setBody('');
          setClose(false);
          setNotice(close ? '답변을 남기고 문의를 완료했어요.' : '답변을 저장했어요.');
        });
      }}>
        <fieldset className="meeting-plain meeting-fields" disabled={!enabled}>
          <div className="meeting-field"><label htmlFor={bodyId}>답변</label>
            <textarea id={bodyId} value={body} required maxLength={4000} rows={3} onChange={event => setBody(event.target.value)} /></div>
          <label className="support-check"><input type="checkbox" checked={close}
            onChange={event => setClose(event.target.checked)} />문의도 완료 처리</label>
          <div className="team-actions"><button className="team-primary" disabled={!body.trim()}>답변 저장</button></div>
        </fieldset>
      </form>}
    </>}
    <RequestError error={action.error} />
    {notice && <p className="team-message" role="status">{notice}</p>}
    <button className="team-text-button" type="button" disabled={!enabled} onClick={query.reload}>문의 새로고침</button>
  </section>;
}

function RunConsole(props: SelectableProps) {
  const [filter, setFilter] = useState('');
  const [selected, setSelected] = useState<string | null>(props.initialSelection ?? null);
  const read = useCallback((cursor: string | null, signal: AbortSignal) => listRuns(filter, cursor, signal), [filter]);
  const catalog = useCatalog(read, props.active, props.checkSession);
  const detail = selected && <RunPanel key={selected} {...props} id={selected} onChange={catalog.reload} />;
  return <>
    {props.initialSelection && detail}
    <section className="team-card catalog-panel" aria-label="자동화 현황">
      <h2>자동화 현황</h2>
      <Filter label="작업 상태" value={filter} choices={runStates} change={value => { setFilter(value); setSelected(null); }} />
      <CatalogStatus catalog={catalog} empty="이 상태의 자동화 작업이 없어요." />
      <ul className="meeting-preparations catalog-items">
        {catalog.data?.items.map(run => <li className="notice-heading" key={run.id}>
          <div><strong>{jobKinds[run.kind] ?? run.kind}</strong> · {runStates[run.status]}
            <p className="team-meta"><SeoulDate value={run.updatedAt} /> · {run.attempts}회 시도</p></div>
          <button className="team-secondary" type="button" aria-pressed={selected === run.id}
            onClick={() => setSelected(run.id)}>실행 이력 열기</button>
        </li>)}
      </ul>
      <CatalogMore catalog={catalog} />
    </section>
    {!props.initialSelection && detail}
  </>;
}

function RunPanel({ id, active, accountId, checkSession, onChange }: Props & { id: string; onChange: () => void }) {
  const read = useCallback((signal: AbortSignal) => getRun(id, signal), [id]);
  const query = useTeamQuery(read, active, checkSession, true);
  const action = useSupportAction(checkSession);
  const [reason, setReason] = useState<ReviewReason>('ATTENDANCE_UNCONFIRMED');
  const [message, setMessage] = useState('');
  const [notice, setNotice] = useState('');
  const form = useId();
  const enabled = active && !query.checking && !action.busy;
  const data = query.result.kind === 'ready' && !query.result.refreshFailure ? query.result.data : null;
  return <section className="team-card catalog-panel" aria-label="실행 상세">
    <h2>실행 이력</h2>
    {!data && query.checking && <p role="status">실행 이력을 불러오고 있어요.</p>}
    <RequestError error={query.result.kind === 'error' ? query.result.error : query.result.kind === 'ready'
      ? query.result.refreshFailure?.error : null} />
    {data && <>
      <p><strong>{jobKinds[data.run.kind] ?? data.run.kind}</strong> · {runStates[data.run.status]}</p>
      <DeliveryDetails delivery={data.run.delivery} />
      {data.run.delivery.retryable && <div className="team-actions"><button className="team-secondary" type="button"
        disabled={!enabled} onClick={() => void action.submit(['retry', id], async (key, signal) => {
          await retryRun(id, accountId, key, signal);
          if (signal.aborted) return;
          setNotice('실패 작업을 다시 예약했어요.');
          query.reload();
          onChange();
        })}>실패 작업 재시도</button></div>}
      <ul className="meeting-preparations catalog-items">
        {data.events.map((entry, index) => <li key={entry.at + '-' + index}>
          <strong>{eventLabel(entry.event)}</strong>
          <p className="team-meta">{entry.actorName && `${entry.actorName} · `}
            {entry.attempt !== null && `${entry.attempt}회 · `}<SeoulDate value={entry.at} /></p>
        </li>)}
      </ul>
      {data.run.meetingId && <form className="meeting-editor" onSubmit={event => {
        event.preventDefault();
        if (!message.trim()) return;
        void action.submit(['review', reason, message.trim()], async (key, signal) => {
          await requestReview(id, accountId, reason, message.trim(), key, signal);
          if (signal.aborted) return;
          setMessage('');
          setNotice('팀장 확인 요청을 등록했어요.');
          query.reload();
          onChange();
        });
      }}>
        <fieldset className="meeting-plain meeting-fields" disabled={!enabled}>
          <legend>팀장 확인 요청</legend>
          <div className="meeting-field"><label htmlFor={form + '-reason'}>확인할 작업</label>
            <select value={reason} id={form + '-reason'} onChange={event => setReason(event.target.value as ReviewReason)}>
              {Object.entries(reviewReasons).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select></div>
          <div className="meeting-field"><label htmlFor={form + '-message'}>확인 요청 내용</label>
            <textarea id={form + '-message'} value={message} onChange={event => setMessage(event.target.value)}
              required maxLength={500} rows={3} /></div>
          <div className="team-actions"><button className="team-primary" disabled={!message.trim()}>팀장에게 요청</button></div>
        </fieldset>
      </form>}
    </>}
    <RequestError error={action.error} />
    {notice && <p className="team-message" role="status">{notice}</p>}
    <button type="button" className="team-text-button" disabled={!enabled} onClick={query.reload}>실행 이력 새로고침</button>
  </section>;
}

export function OperationsPage({ permitted, master, aiUsage, incidentAccess, ...props }: Props & { permitted: boolean; master: boolean; aiUsage: boolean; incidentAccess: boolean }) {
  type Tab = 'overview' | OverviewDestination | 'entitlements' | 'roles';
  const [{ tab, id }, setDestination] = useState<{ tab: Tab; id?: string }>({ tab: 'overview' });
  const focusDestination = useRef(false);
  function setTab(tab: Tab, id?: string) {
    focusDestination.current = true;
    setDestination({ tab, id });
  }
  if (!permitted && !aiUsage && !incidentAccess) return <section className="team-card"><PageHeading>운영 화면을 열 수 없어요</PageHeading>
    <p>현재 계정의 운영 권한을 확인해 주세요.</p></section>;
  return <>
    <div className="team-page-heading"><PageHeading>서비스 운영</PageHeading></div>
    <div className="team-actions operations-tabs" aria-label="서비스 운영 화면">
      <button type="button" className="team-secondary" aria-pressed={tab === 'overview'}
        onClick={() => setTab('overview')}>운영 요약</button>
      {(permitted || master) && <button type="button" className="team-secondary" aria-pressed={tab === 'tickets'} onClick={() => setTab('tickets')}>운영 문의함</button>}
      {permitted && <>
      <button type="button" className="team-secondary" aria-pressed={tab === 'runs'} onClick={() => setTab('runs')}>자동화 현황</button>
      <button type="button" className="team-secondary" aria-pressed={tab === 'entitlements'}
        onClick={() => setTab('entitlements')}>팀 이용 범위</button></>}
      {aiUsage && <button type="button" className="team-secondary" aria-pressed={tab === 'usage'} onClick={() => setTab('usage')}>AI 호출 통계</button>}
      {master && <button type="button" className="team-secondary" aria-pressed={tab === 'roles'} onClick={() => setTab('roles')}>역할 관리</button>}
      {incidentAccess && <button type="button" className="team-secondary" aria-pressed={tab === 'incidents'}
        onClick={() => setTab('incidents')}>서비스 장애</button>}
    </div>
    <div className="operations-content" key={tab + (id ?? '')} tabIndex={-1} ref={element => {
      if (element && focusDestination.current) {
        focusDestination.current = false;
        element.focus();
      }
    }}>
      {tab === 'overview' && <OperatorOverview {...props} {...{ permitted, aiUsage, incidentAccess }} open={setTab} />}
      {incidentAccess && tab === 'incidents' && <IncidentConsole {...props} initialSelection={id} />}
      {aiUsage && tab === 'usage' && <AiUsagePanel {...props} />}
      {master && tab === 'roles' && <ServiceRoles {...props} />}
      {(permitted || master) && tab === 'tickets' && <OperatorTickets {...props} initialSelection={id} />}
      {permitted && tab === 'runs' && <RunConsole {...props} initialSelection={id} />}
      {permitted && tab === 'entitlements' && <EntitlementOperations {...props} />}
    </div>
  </>;
}
