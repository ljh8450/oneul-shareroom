import { useEffect, useState } from 'react';
import { DayTime } from '../../shared/ui/SeoulDate';
import { meetingPath } from '../../teamEntry';
import { MobileIcon } from '../../MobileIcon';
import type { PersonalTask, Today } from './todayApi';

type Meeting = Today['meetings'][number];

export function preparationTarget(tasks: PersonalTask[]) {
  return (tasks.find(task => !task.completedAt) ?? tasks[0]).id;
}

export function preparationLabel(tasks: PersonalTask[]) {
  const pending = tasks.filter(task => !task.completedAt).length;
  return pending ? '남은 준비 ' + pending + '건' : '담은 준비 모두 완료';
}

// Surface the next meeting when other entries precede it, keeping the timeline chronological.
export function MeetingPreview({ meetings, first, day, labels, preparationsFor, jump }: {
  meetings: Meeting[]; first: Today['events'][number] | Meeting; day: string;
  labels: Map<string, string>; preparationsFor: (meeting: Meeting) => PersonalTask[] | undefined;
  jump: (id: string) => void;
}) {
  const [now, setNow] = useState(Date.now);
  const next = meetings.find(meeting => Date.parse(meeting.startsAt) > now);
  useEffect(() => {
    if (!next) return;
    const delay = Date.parse(next.startsAt) - Date.now();
    const timer = window.setTimeout(() => setNow(Date.now()), Math.min(delay + 1, 86_400_000));
    return () => window.clearTimeout(timer);
  }, [next, now]);

  const meeting = next ?? meetings.at(-1);
  if (!meeting || meeting === first || !labels.has(meeting.teamId)) return null;
  const tasks = preparationsFor(meeting);
  return <div className="meeting-preview">
    <a id="meeting-preview-link" href={meetingPath(meeting.teamId, meeting.id)}>
      <span className="preview-when"><MobileIcon name="team" />{next ? '다음 팀 일정' : '팀 일정'}
        <DayTime value={meeting.startsAt} date={day} />
      </span>
      <strong>{meeting.title}<MobileIcon name="right" /></strong>
      <span className="preview-team">{labels.get(meeting.teamId)}</span>
    </a>
    {tasks && <button type="button" className="team-secondary" aria-describedby="meeting-preview-link"
      onClick={() => jump(preparationTarget(tasks))}>
      {preparationLabel(tasks)}<MobileIcon name="right" />
    </button>}
  </div>;
}
