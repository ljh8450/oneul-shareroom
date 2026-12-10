import type { DeviceKind } from './devicePush';
import { hasErrorStatus, isOpenMeeting, setMeetingReminder } from './features/meeting/meetingApi';
import type { Meeting } from './features/meeting/meetingApi';
import { notificationsPath } from './teamEntry';
import { useTeamAction } from './shared/api/useTeamRequests';

export function MeetingReminder({ meeting, accountId, enabled, device, verified, checkSession, onSaved, recheck }: {
  meeting: Meeting; accountId: string; enabled: boolean; device: DeviceKind; verified: boolean;
  checkSession: () => void;
  onSaved: (enabled: boolean) => void;
  recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
}) {
  const action = useTeamAction(checkSession);
  const upcoming = isOpenMeeting(meeting) && (!meeting.startsAt || Date.parse(meeting.startsAt) > Date.now());
  const gap = enabled && upcoming && device !== 'registered' && device !== 'checking';
  return <section className="meeting-reminder" aria-labelledby="meeting-reminder-title">
    <h2 id="meeting-reminder-title">회차 알림</h2>
    <p role="status">{enabled ? '이 회차의 알림을 켰어요.' : '이 회차의 알림이 꺼져 있어요.'}</p>
    {!upcoming && <p>이미 시작했거나 종료된 회차예요.</p>}
    {upcoming && enabled && !meeting.startsAt && <p>시작 시각이 확정되면 알림을 예약해요.</p>}
    {gap && <p>이 기기에서 알림을 받으려면 <a className="team-text-link" href={notificationsPath}>알림 설정</a>을 확인해 주세요.</p>}
    {(upcoming || enabled) && <button className="team-secondary" type="button"
      aria-disabled={!verified || action.busy} onClick={() => {
        if (!verified) return;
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
    {action.error != null && <p className="team-message team-error" role="alert">
      {hasErrorStatus(action.error, 409)
        ? '현재 회차에는 알림을 켤 수 없어요. 최신 일정을 확인해 주세요.'
        : '알림 설정을 저장했는지 확인하지 못했어요. 같은 버튼으로 다시 시도할 수 있어요.'}
    </p>}
  </section>;
}
