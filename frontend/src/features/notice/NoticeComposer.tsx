import { useId, useLayoutEffect, useRef, useState } from 'react';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { fromInputTime, SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { composeNotice } from './noticeApi';
import type { NoticeCompose, NoticeDispatch } from './noticeApi';
import type { TeamMember } from '../team/teamApi';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { TeamApiError } from '../../shared/api/http';

export function NoticeComposer({ teamId, meetingId, accountId, members, verified, checkSession, source, onSent, chatEditor }: {
  teamId: string; meetingId?: string; accountId: string; members: TeamMember[]; verified: boolean;
  checkSession: () => void; source?: { id: string; body: string }; onSent?: (dispatch: NoticeDispatch) => void;
  chatEditor?: { open: boolean; setOpen: (open: boolean) => void };
}) {
  const heading = useId();
  const [localOpen, setLocalOpen] = useState(false);
  const { open, setOpen } = chatEditor ?? { open: localOpen, setOpen: setLocalOpen };
  const [title, setTitle] = useState('');
  const [body, setBody] = useState(source?.body ?? '');
  const [audience, setAudience] = useState<NoticeCompose['audience']>('SELECTED');
  const [selected, setSelected] = useState<string[]>([]);
  const [when, setWhen] = useState<'now' | 'later'>('now');
  const [time, setTime] = useState('');
  const [review, setReview] = useState<NoticeCompose | null>(null);
  const [message, setMessage] = useState('');
  const [validation, setValidation] = useState('');
  const request = useRef<{ signature: string; key: string } | null>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const draft = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const dialog = draft.current;
    if (!dialog) return;
    dialog.showModal();
    return () => dialog.close();
  }, [open]);
  const action = useTeamAction(checkSession);
  const recipients = members.filter(member => selected.includes(member.membershipId));
  const disabled = !verified || action.busy;
  const titleText = source ? '선택한 채팅으로 공지 작성' : meetingId ? '회차 공지 작성' : '팀 공지 작성';

  function closeEditor() {
    setOpen(false);
    requestAnimationFrame(() => trigger.current?.focus());
  }

  async function send(signal: AbortSignal) {
    if (!review) return;
    const signature = JSON.stringify(review);
    if (request.current?.signature !== signature) request.current = { signature, key: crypto.randomUUID() };
    let saved: NoticeDispatch;
    try {
      saved = await composeNotice(teamId, meetingId, accountId, review, request.current.key, signal);
    } catch (error) {
      if (!signal.aborted && review.deliverAt && error instanceof TeamApiError && error.code === 'VALIDATION_FAILED') {
        setReview(null);
        setValidation('예약 시간을 서버의 현재 시각보다 늦게 설정하고 입력값을 확인해 주세요.');
        return;
      }
      throw error;
    }
    if (signal.aborted) return;
    request.current = null;
    setTitle('');
    setBody(source?.body ?? '');
    setSelected([]);
    setTime('');
    setWhen('now');
    setReview(null);
    closeEditor();
    setMessage(saved.status === 'PENDING' ? '공지를 예약했어요. 팀의 공지 내역에서 취소할 수 있어요.'
      : saved.status === 'CANCELED' ? '이 공지는 이미 취소됐어요.' : `${saved.recipientCount}명의 알림함에 공지를 보냈어요.`);
    onSent?.(saved);
  }

  const editor = open && <form aria-labelledby={heading} className="meeting-editor" onSubmit={event => {
      event.preventDefault();
      const deliverAt = when === 'later' ? fromInputTime(time) : null;
      // Only the server knows whether the scheduled instant is still in the future.
      if (when === 'later' && (!deliverAt || !Number.isFinite(Date.parse(deliverAt)))) {
        setValidation('현재보다 이후의 예약 시간을 선택해 주세요.');
        return;
      }
      setValidation('');
      action.setError(null);
      setReview({ title: title.trim(), body: body.trim(), audience,
        membershipIds: audience === 'SELECTED' ? recipients.map(member => member.membershipId) : [],
        deliverAt, sourceMessageId: source?.id ?? null });
    }}>
      <div className="notice-heading">
        <h3 id={heading}>{titleText}</h3>
        {chatEditor && <button className="chat-close" type="button" aria-label="공지 작성 닫기" disabled={action.busy}
          onClick={closeEditor}><svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true">
          <path d="M6 6l12 12M6 18L18 6" stroke="currentColor" strokeLinecap="round" strokeWidth="2"/>
        </svg></button>}
      </div>
      <fieldset className="meeting-plain meeting-fields" disabled={disabled || review !== null}>
        {source && <p className="team-meta meeting-summary">출처 · {source.body}</p>}
        <label>공지 제목<input autoFocus={!chatEditor} value={title} onChange={event => setTitle(event.target.value)} required maxLength={120} /></label>
        <div className="meeting-field">
          <label htmlFor={heading + '-body'}>공지 내용</label>
          <textarea id={heading + '-body'} value={body} onChange={event => setBody(event.target.value)} required maxLength={2000} rows={3} />
        </div>
        <div className="meeting-field">
          <label htmlFor={heading + '-audience'}>받는 사람</label>
          <select id={heading + '-audience'} value={audience}
            onChange={event => setAudience(event.target.value === 'TEAM' ? 'TEAM' : 'SELECTED')}>
            <option value="SELECTED">선택한 멤버</option><option value="TEAM">팀 전체</option>
          </select>
        </div>
        {audience === 'SELECTED' && <fieldset className="notice-member-list">
          <legend>멤버 선택</legend>
          {members.map(member => <label key={member.membershipId}>
            <input type="checkbox" checked={selected.includes(member.membershipId)} onChange={event => {
              const checked = event.target.checked;
              setSelected(previous => checked ? [...previous, member.membershipId]
                : previous.filter(id => id !== member.membershipId));
            }} />{member.displayName}{member.accountId === accountId ? ' (나)' : ''}
          </label>)}
        </fieldset>}
        <div className="meeting-field">
          <label htmlFor={heading + '-time'}>발송 시점</label>
          <select id={heading + '-time'} value={when} onChange={event => setWhen(event.target.value === 'later' ? 'later' : 'now')}>
            <option value="now">즉시</option><option value="later">예약</option>
          </select>
        </div>
        {when === 'later' && <label>예약 시간 (서울 기준)<input type="datetime-local" required value={time}
          onChange={event => { setTime(event.target.value); setValidation(''); }} /></label>}
        {validation && <p role="alert" className="team-error">{validation}</p>}
        <div className="team-actions">
          <button className="team-primary" disabled={!title.trim() || !body.trim()
            || (audience === 'SELECTED' && (!recipients.length || recipients.length > 100))}>발송 내용 확인</button>
          <button type="button" className="team-text-button" onClick={closeEditor}>닫기</button>
        </div>
      </fieldset>
    </form>;
  return <div className="notice-composer">
    {!open && !chatEditor && <button ref={trigger} className="team-secondary" type="button" disabled={disabled} onClick={() => {
      action.setError(null);
      setMessage('');
      setOpen(true);
    }}>{titleText}</button>}
    {chatEditor && open ? <dialog className="team-dialog chat-notice-draft" aria-labelledby={heading} ref={draft}
      onCancel={event => { event.preventDefault(); if (!action.busy) closeEditor(); }}>
      {editor}
    </dialog> : editor}
    {review && <ConfirmationDialog title="공지 내용을 확인해 주세요" description={<>
      <strong>{review.title}</strong><span className="notice-review-body">{review.body}</span>
      <span className="notice-review-body">받는 사람 · {review.audience === 'TEAM' ? '발송 시점에 참여 중인 팀 전체'
        : review.membershipIds.map(id => members.find(member => member.membershipId === id)?.displayName ?? '이전 멤버').join(', ')}</span>
      <span className="notice-review-body">발송 · {review.deliverAt ? <SeoulDate value={review.deliverAt} /> : '즉시'}</span>
    </>} button={review.deliverAt ? '공지 예약' : '공지 보내기'} destructive={false}
      busy={disabled} error={action.error} close={() => setReview(null)} confirm={event => {
        event.preventDefault();
        void action.run(send);
      }} />}
    {!review && <RequestError error={action.error} />}
    {message && !open && <p className="team-message" role="status">{message}</p>}
  </div>;
}
