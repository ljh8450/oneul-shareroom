import { useMobileViews } from '../../shared/ui/useMobileViews';
import { useEffect, useRef, useState } from 'react';
import { finalizeMeeting, hasErrorStatus, isOpenMeeting, isUncertainWrite } from './meetingApi';
import type { FinalizeWrite, Material, Meeting, Preparation } from './meetingApi';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import { RequestError } from '../../shared/ui/RequestError';
import { PageHeading } from '../../shared/ui/PageHeading';
import { emptyMeeting, MeetingBadge, MeetingFields, meetingTextRef, meetingWrite } from './MeetingFields';
import type { TeamMember } from '../team/teamApi';
import { meetingPath, navigateTo } from '../../teamEntry';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { pendingWrite } from '../../shared/api/pendingWrite';

type Recovery = 'check' | 'retry' | 'completed';
type Pending = { key: string; body: FinalizeWrite; serialized: string };

export function MeetingFinalization({ meeting, preparations, materials, members, accountId, checkSession, refresh, recheck }: {
  meeting: Meeting; preparations: Preparation[]; materials: Material[]; members: TeamMember[]; accountId: string; checkSession: () => void;
  refresh: (signal: AbortSignal) => Promise<Meeting>;
  recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
}) {
  const views = useMobileViews('요약');
  const [version, setVersion] = useState(meeting.version);
  const [summary, setSummary] = useState('');
  const [next, setNext] = useState(emptyMeeting);
  const [pickedTitles, setPickedTitles] = useState<string[]>([]);
  const [selected, setSelected] = useState<string[]>([]);
  const [recovery, setRecovery] = useState<Recovery | null>(null);
  const [notice, setNotice] = useState('');
  const [posted, setPosted] = useState(false);
  const pending = useRef<Pending | null>(null);
  const recoveryButton = useRef<HTMLButtonElement>(null);
  const missingButton = useRef<HTMLButtonElement>(null);
  const errorRef = useRef<HTMLDivElement>(null);
  const noticeRef = useRef<HTMLParagraphElement>(null);
  const action = useTeamAction(checkSession);
  const open = isOpenMeeting(meeting);
  const currentPath = meetingPath(meeting.teamId, meeting.id);
  const missing = selected.filter(id => !materials.some(material => material.id === id));
  // A title is the only reusable field. Identical titles from different assignees need one choice.
  const titles = [...new Set(preparations.map(item => item.title.trim()))];
  const pendingPreparations = pickedTitles.length > 0;

  useEffect(() => {
    if (action.busy) return;
    if (open && recovery !== 'check' && missing.length) {
      missingButton.current?.focus();
      return;
    }
    if (action.error && recovery !== 'check' && recovery !== 'completed') {
      errorRef.current?.focus();
      return;
    }
    if (recovery === 'check' || recovery === 'completed') recoveryButton.current?.focus();
    if (notice && recovery === 'retry') noticeRef.current?.focus();
  }, [recovery, action.busy, action.error, missing.length, open, notice]);

  function save(request: Pending) {
    setPosted(true);
    void action.run(async signal => {
      try {
        const intent = await pendingWrite(accountId, currentPath + '/finalize', request.serialized, request.key);
        if (signal.aborted) return;
        request.key = intent.key;
        const saved = await finalizeMeeting(meeting.teamId, meeting.id, accountId, request.body, request.key, signal);
        intent.complete();
        if (!signal.aborted) navigateTo(meetingPath(meeting.teamId, saved.meeting.id), { replace: true });
      } catch (error) {
        if (!signal.aborted && (isUncertainWrite(error) || hasErrorStatus(error, 409))) setRecovery('check');
        await recheck(error, signal);
        throw error;
      }
    });
  }

  function inspect() {
    void action.run(async signal => {
      const current = await refresh(signal);
      if (signal.aborted) return;
      if (!isOpenMeeting(current)) {
        setRecovery('completed');
        setNotice(current.nextMeetingId
          ? '이미 마무리된 회차예요. 기록을 열거나 내가 저장한 내용인지 확인할 수 있어요.'
          : '회차가 취소됐어요. 회차 상세에서 최신 상태를 확인하세요.');
        return;
      }
      setVersion(current.version);
      setRecovery('retry');
      setNotice(current.version === version
        ? '아직 열린 회차예요. 보관한 입력으로 다시 저장할 수 있어요.'
        : '최신 상태를 불러왔어요. 아래 입력을 확인한 뒤 다시 저장하세요.');
    });
  }

  return <>
    <a className="team-text-link team-back" href={currentPath}>‹ 회차 상세</a>
    <div className="team-page-heading">
      <div><PageHeading>회차 마무리</PageHeading><p>{meeting.title}</p></div>
      <MeetingBadge meeting={meeting} />
    </div>
    {views.navigation('마무리 단계', ['요약', '다음 회차', '준비', '시각·링크', '자료', '저장된 회차'])}
    <div className="meeting-finalization-grid">
      <form className="team-card meeting-fields" aria-label="회차 마무리" {...views.panel('요약', '다음 회차', '준비', '시각·링크', '자료')}
        onInvalidCapture={event => {
          const input = event.target as HTMLInputElement;
          if (!matchMedia('(max-width: 640px)').matches) return;
          if (input.closest('[data-mobile-hidden]')) {
            event.preventDefault();
            if (input !== event.currentTarget.querySelector(':invalid:not(fieldset)')) return;
            views.select(input.id === 'meeting-summary' ? '요약' : input.closest('[data-preparations]') ? '준비'
              : input.closest('[data-schedule]') ? '시각·링크' : '다음 회차');
            requestAnimationFrame(() => {
              input.closest('form')?.scrollIntoView({ block: 'start' });
              input.reportValidity();
            });
          }
        }} onSubmit={event => {
        event.preventDefault();
        if (action.busy || !open || recovery === 'check' || missing.length || pendingPreparations) return;
        const body: FinalizeWrite = {
          expectedVersion: version, summary: summary.trim(),
          nextMeeting: { ...meetingWrite(next), materialIds: selected },
        };
        const serialized = JSON.stringify(body);
        if (pending.current?.serialized !== serialized) pending.current = { key: crypto.randomUUID(), body, serialized };
        setNotice('');
        save(pending.current);
      }}>
        {action.error != null && <div ref={errorRef} tabIndex={-1}><RequestError error={action.error} /></div>}
        {recovery === 'check' && <div className="meeting-recovery">
          <p>입력을 보관했어요. 다시 저장하기 전에 결과를 확인하세요.</p>
          <button className="team-secondary" type="button" ref={recoveryButton} disabled={action.busy} onClick={inspect}>
            저장 결과 확인
          </button>
        </div>}
        {notice && <p ref={noticeRef} tabIndex={-1} className="team-message" role="status">{notice}</p>}
        {!open && <div className="team-actions">
          <a className="team-secondary" href={currentPath}>이번 기록 보기</a>
          {meeting.nextMeetingId && <a className="team-primary" href={meetingPath(meeting.teamId, meeting.nextMeetingId)}>
            다음 회차 보기
          </a>}
          {recovery === 'completed' && meeting.nextMeetingId && pending.current &&
            <button className="team-secondary" type="button" ref={recoveryButton} disabled={action.busy}
              onClick={() => { if (pending.current) save(pending.current); }}>내 저장 결과 다시 확인</button>}
        </div>}
        {(open || posted) && <fieldset className="meeting-plain" disabled={action.busy || recovery === 'check' || !open}>
          <div className="meeting-field" {...views.panel('요약')}>
            <label htmlFor="meeting-summary"><span>이번 회차 요약 <small aria-hidden="true">(필수)</small></span></label>
            <textarea ref={meetingTextRef('이번 회차 요약', 4000)} id="meeting-summary" required rows={2}
              value={summary} onChange={event => setSummary(event.target.value)} />
          </div>
          <div className="meeting-form-section" {...views.panel('다음 회차', '준비', '시각·링크')}>
            <h2 className="next-meeting-label">다음 회차</h2>
            <MeetingFields openSchedule={() => views.select('시각·링크')} mobileStep={views.current} draft={next} onChange={setNext}
              members={members} titleLabel="다음 회차 제목" reuse={titles.length || pendingPreparations ? {
                source: meeting.title.match(/(?:^|\s)(\d+회차)$/)?.[1] ?? '이번 회차',
                titles, picked: pickedTitles, onPick: setPickedTitles,
              } : undefined} />
          </div>
          {missing.length > 0 && <div>
            <p className="team-error">선택한 자료 중 {missing.length}건을 열 수 없어요.</p>
            <button ref={missingButton} className="team-secondary" type="button" onClick={() => setSelected(selected.filter(id => !missing.includes(id)))}>
              열 수 없는 자료 선택 해제
            </button>
          </div>}
          <details className="meeting-carry" {...views.panel('자료')} open={views.current === '자료'}>
            <summary>다음 회차에 가져올 자료 · {selected.length}건 선택</summary>
            <fieldset className="meeting-group" aria-label="다음 회차에 가져올 자료">
              {materials.length ? <ul className="meeting-material-options">
                {materials.map(item => <li key={item.id}><label className="meeting-check">
                  <input type="checkbox" checked={selected.includes(item.id)} onChange={event => {
                    setSelected(event.target.checked ? [...selected, item.id] : selected.filter(id => id !== item.id));
                  }} disabled={selected.length >= 30 && !selected.includes(item.id)} />
                  <span><strong>{item.title}</strong><small>{item.sourceMeetingTitle}</small></span>
                </label></li>)}
              </ul> : <p>가져올 팀 자료가 없어요.</p>}
            </fieldset>
          </details>
          <div className="finalize-actions">
            {pendingPreparations ? <p className="preparation-reminder" role="status">
              {views.current === '준비' ? <>선택한 준비를 추가한 뒤<br />마무리를 저장해 주세요.</>
                : <>준비 항목에서 선택을 추가하거나 해제해 주세요.</>}
            </p> : <p className="mobile-review">{summary.trim() ? '요약 작성됨' : '요약 필요'} · {next.title.trim() ? '제목 작성됨' : '제목 필요'}<br />
                준비 {next.preparations.length}건 · 자료 {selected.length}건</p>}
            <button className="team-primary" disabled={Boolean(missing.length) || pendingPreparations}>
              {action.busy ? '저장 중' : recovery === 'retry' ? '다시 저장' : '마무리 저장'}
            </button>
          </div>
        </fieldset>}
      </form>
      <aside className="team-card meeting-current-context" {...views.panel('저장된 회차')}>
        <h2>현재 저장된 회차</h2>
        <p><strong>{meeting.title}</strong></p>
        <p>{meeting.startsAt ? <SeoulDate value={meeting.startsAt} /> : '일정 미정'}</p>
        {meeting.summary && <p className="meeting-summary">{meeting.summary}</p>}
      </aside>
    </div>
  </>;
}
