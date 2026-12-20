import { useEffect, useState } from 'react';
import type { DeviceKind } from './devicePush';
import { ReminderDevice } from './ReminderDevice';
import { hasErrorStatus, isOpenMeeting, setMeetingReminder } from '../meeting/meetingApi';
import type { Meeting } from '../meeting/meetingApi';
import { teamPath } from '../../teamEntry';
import { toInputTime } from '../../shared/ui/SeoulDate';
import { useTeamAction } from '../../shared/api/useTeamRequests';

const leadTime = 10 * 60 * 1000;

function useReminderTime(start: number | null) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (start == null) return;
    let timer: number;
    function check() {
      window.clearTimeout(timer);
      const time = Date.now();
      setNow(time);
      if (start == null || start <= time) return;
      const next = start - leadTime > time ? start - leadTime : start;
      timer = window.setTimeout(check, Math.min(next - time, 2_147_483_647));
    }
    check();
    document.addEventListener('visibilitychange', check);
    return () => {
      window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', check);
    };
  }, [start]);
  return now;
}

export function MeetingReminder({ meeting, accountId, enabled, device, verified, checkSession, onSaved, recheck }: {
  meeting: Meeting; accountId: string; enabled: boolean; device: DeviceKind; verified: boolean;
  checkSession: () => void;
  onSaved: (enabled: boolean) => void;
  recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
}) {
  const action = useTeamAction(checkSession);
  const start = meeting.startsAt ? Date.parse(meeting.startsAt) : null;
  const now = useReminderTime(start);
  const upcoming = isOpenMeeting(meeting) && (start == null || start > now);
  const due = start == null ? null : start - leadTime;
  const at = due == null ? '' : new Date(due).toISOString();
  return <section className="meeting-reminder" aria-labelledby="meeting-reminder-title">
    <div className="meeting-section-heading"><h2 id="meeting-reminder-title">회차 알림</h2>
      {upcoming && <strong className="reminder-time">시작 10분 전</strong>}
    </div>
    {upcoming ? <>
      <p role="status">{enabled ? '이 회차의 알림을 켰어요.' : '이 회차의 알림이 꺼져 있어요.'}</p>
      {due == null ? <p>{enabled ? '시작 시각이 확정되면 알림을 예약해요.' : '미리 켜 두면 시작 시각이 확정될 때 예약해요.'}</p>
        : due > now ? <p>{enabled ? '알림 시각' : '켰을 때 알림 시각'} · <time dateTime={at}>{toInputTime(at).replace('T', ' ')} 서울</time></p>
        : <p>{enabled ? '시작까지 10분 이내예요. 이미 보낸 알림은 다시 보내지 않아요.'
          : '시작까지 10분 이내예요. 지금 켜면 등록한 기기에 바로 발송을 시도해요.'}</p>}
      <ReminderDevice device={device} />
    </> : <p role="status">{meeting.status === 'CANCELED'
      ? '취소된 회차에는 시작 알림이 발송되지 않아요.' : '이미 시작했거나 종료된 회차예요.'}</p>}
    {(upcoming || enabled) && <button className="team-secondary" type="button"
      aria-disabled={!verified || action.busy} onClick={() => {
        if (!verified || action.busy) return;
        void action.run(async signal => {
          try {
            const value = await setMeetingReminder(meeting.teamId, meeting.id, accountId, !enabled, signal);
            if (!signal.aborted) onSaved(value);
          } catch (error) {
            await recheck(error, signal);
            throw error;
          }
        });
      }}>{action.busy ? '저장 중' : enabled ? '회차 알림 끄기' : '회차 알림 켜기'}</button>}
    {action.error != null && (upcoming || !hasErrorStatus(action.error, 409)) && <p className="team-message team-error" role="alert">
      {hasErrorStatus(action.error, 409)
        ? '현재 회차에는 알림을 켤 수 없어요. 최신 일정을 확인해 주세요.'
        : '알림 설정을 저장했는지 확인하지 못했어요. 같은 버튼으로 다시 시도할 수 있어요.'}
    </p>}
    <div className="reminder-team-link"><span>일정 변경·취소, 역할·담당 안내는 따로 선택해요.</span>
      <a className="team-text-link" href={teamPath(meeting.teamId) + '#team-reminders'}>팀 자동 안내</a>
    </div>
  </section>;
}
