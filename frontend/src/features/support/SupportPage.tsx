import { useMobileViews } from '../../shared/ui/useMobileViews';
import { FailureLookup } from '../../FailureLookup';
import { useCallback, useId, useState } from 'react';
import { CatalogMore, CatalogStatus } from '../meeting/AttachmentPanel';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { PageHeading } from '../../shared/ui/PageHeading';
import { getMeetings } from '../meeting/meetingApi';
import { createTicket, listMyTickets, ticketCategories, ticketStates } from './supportApi';
import type { Ticket, TicketWrite } from './supportApi';
import { listTeams } from '../team/teamApi';
import { useCatalog } from '../../shared/api/useCatalog';
import { useSupportAction } from './useSupportAction';
import { useTeamQuery } from '../../shared/api/useTeamRequests';

export function TicketDetails({ ticket }: { ticket: Ticket }) {
  return <>
    <p className="team-meta">{ticket.teamId ? '팀 문의' : '일반 문의'} · {ticketCategories[ticket.category]} · {ticketStates[ticket.status]} · <SeoulDate value={ticket.createdAt} /></p>
    <p className="meeting-summary">{ticket.body}</p>
    {ticket.replies.length > 0 && <ul className="meeting-preparations support-replies" aria-label="운영자 답변">
      {ticket.replies.map((reply, index) => <li key={reply.repliedAt + '-' + index}>
        <p className="meeting-summary">{reply.body}</p>
        <p className="team-meta">운영자 답변 · <SeoulDate value={reply.repliedAt} /></p>
      </li>)}
    </ul>}
  </>;
}

export function SupportPage({ accountId, active, checkSession }: {
  accountId: string; active: boolean; checkSession: () => void;
}) {
  const [draft, setDraft] = useState<TicketWrite>({ teamId: null, meetingId: null, category: 'OTHER', title: '', body: '' });
  const [notice, setNotice] = useState('');
  const teams = useTeamQuery(listTeams, active, checkSession);
  const readMeetings = useCallback((signal: AbortSignal) => getMeetings(draft.teamId ?? '', signal), [draft.teamId]);
  const meetings = useTeamQuery(readMeetings, active && !!draft.teamId, checkSession);
  const tickets = useCatalog(listMyTickets, active, checkSession);
  const action = useSupportAction(checkSession);
  const form = useId();
  const roster = teams.result.kind === 'ready' ? teams.result.data.items : [];
  const choices = meetings.result.kind === 'ready'
    ? [meetings.result.data.current, ...meetings.result.data.recent].filter(meeting => meeting !== null) : [];
  const selected = draft.teamId === null || roster.some(team => team.id === draft.teamId);
  const views = useMobileViews('문의 등록');
  const update = (fields: Partial<TicketWrite>) => setDraft(previous => ({ ...previous, ...fields }));

  return <>
    <div className="team-page-heading"><PageHeading>고객센터</PageHeading></div>
    {views.navigation('문의 보기', ['문의 등록', '내용 작성', '내 문의'])}
    <section {...views.panel('문의 등록', '내용 작성')} className="team-card catalog-panel" aria-label="문의 등록" data-compose={views.current === '내용 작성'}>
      <h2>문의 등록</h2>
      {teams.result.kind === 'error' && <><RequestError error={teams.result.error} />
        <button className="team-secondary" type="button" onClick={teams.reload}>팀 목록 다시 불러오기</button></>}
      <form className="meeting-editor" onInvalidCapture={event => {
        if (!matchMedia('(max-width: 640px)').matches) return;
        const field = event.target as HTMLInputElement;
        if (field === event.currentTarget.querySelector('input:invalid, select:invalid, textarea:invalid') && field.closest('[data-mobile-hidden]')) {
          event.preventDefault();
          views.select(selected ? '내용 작성' : '문의 등록');
          requestAnimationFrame(() => field.reportValidity());
        }
      }} onSubmit={event => {
        event.preventDefault();
        if (!selected || !draft.title.trim() || !draft.body.trim()) return;
        const body = { ...draft, title: draft.title.trim(), body: draft.body.trim() };
        setNotice('');
        void action.submit(body, async (key, signal) => {
          await createTicket(accountId, body, key, signal);
          if (signal.aborted) return;
          views.select('문의 등록');
          update({ title: '', body: '' });
          setNotice('문의를 접수했어요. 내 문의에서 답변을 확인할 수 있어요.');
          tickets.reload();
        });
      }}>
        <fieldset className="meeting-plain meeting-fields" disabled={!active || action.busy || teams.checking}>
          <div className="view-panel" {...views.panel('문의 등록')}>
            <div className="meeting-field"><label htmlFor={form + '-team'}>팀</label>
              <select id={form + '-team'} value={draft.teamId ?? ""} onChange={event => update({ teamId: event.target.value || null, meetingId: null })}>
                <option value="">일반 문의 · 팀 없이 접수</option>{roster.map(team => <option value={team.id} key={team.id}>{team.name}</option>)}
              </select></div>
            {selected && draft.teamId && <div className="meeting-field"><label htmlFor={form + '-meeting'}>관련 회차</label>
              <select id={form + '-meeting'} value={draft.meetingId ?? ''} disabled={meetings.checking}
                onChange={event => update({ meetingId: event.target.value || null })}>
                <option value="">회차 선택 안 함</option>{choices.map(meeting => <option value={meeting.id} key={meeting.id}>{meeting.title}</option>)}
              </select>
              {meetings.result.kind === 'error' && <RequestError error={meetings.result.error} />}</div>}
            <div className="meeting-field"><label htmlFor={form + '-category'}>문의 유형</label>
              <select id={form + '-category'} value={draft.category}
                onChange={event => update({ category: event.target.value as TicketWrite['category'] })}>
                {Object.entries(ticketCategories).map(([key, label]) => <option value={key} key={key}>{label}</option>)}
              </select></div>
            <button className="team-primary compose-next" type="button" disabled={!selected}
              onClick={() => views.select('내용 작성')}>문의 내용 작성</button>
          </div>
          <div className="view-panel" {...views.panel('내용 작성')}>
            <button className="team-text-button compose-next" type="button" onClick={() => views.select('문의 등록')}>
              {selected ? (roster.find(team => team.id === draft.teamId)?.name ?? '일반 문의') + ' · ' + ticketCategories[draft.category] + ' 변경' : '먼저 문의할 팀을 선택하세요'}
            </button>
            <label>문의 제목<input value={draft.title} required maxLength={120} onChange={event => update({ title: event.target.value })} /></label>
            <div className="meeting-field"><label htmlFor={form + '-body'}>문의 내용</label>
              <textarea id={form + '-body'} value={draft.body} required maxLength={4000} rows={4}
                onChange={event => update({ body: event.target.value })} /></div>
            <div className="team-actions"><button className="team-primary" disabled={!selected || !draft.title.trim()
                || !draft.body.trim() || (!!draft.meetingId && meetings.checking)}>문의 보내기</button></div>
          </div>
        </fieldset>
      </form>
      <RequestError error={action.error} />
      {notice && <p className="team-message" role="status">{notice}</p>}
    </section>
    <section {...views.panel('내 문의')} className="team-card catalog-panel" aria-label="내 문의">
      <h2>내 문의</h2>
      <FailureLookup key={accountId} active={active} checkSession={checkSession} />
      <CatalogStatus catalog={tickets} empty="등록한 문의가 없어요." />
      <ul className="meeting-preparations catalog-items">
        {tickets.data?.items.map(ticket => <li key={ticket.id}>
          <details><summary><strong>{ticket.title}</strong> · {ticketStates[ticket.status]}</summary>
            <TicketDetails ticket={ticket} /></details>
        </li>)}
      </ul>
      <div className="team-actions"><CatalogMore catalog={tickets} />
        <button className="team-text-button" type="button" disabled={tickets.checking} onClick={tickets.reload}>내 문의 새로고침</button></div>
    </section>
  </>;
}
