import { readTeamJson, TeamApiError, teamErrorMessage, write } from './shared/api/http';
import { teamApiPath } from './features/team/teamApi';

export type MeetingStatus = 'UNSCHEDULED' | 'SCHEDULED' | 'COMPLETED' | 'CANCELED';
export type Meeting = {
  id: string; teamId: string; title: string; startsAt: string | null; callUrl: string | null;
  status: MeetingStatus; summary: string | null; completedAt: string | null;
  previousMeetingId: string | null; nextMeetingId: string | null; version: number;
};
export type MaterialKind = 'TEMPLATE' | 'DECISION' | 'REFERENCE';
export type MaterialWrite = { title: string; kind: MaterialKind; url: string };
export type Material = MaterialWrite & {
  id: string; sourceMeetingId: string | null; sourceMeetingTitle: string | null; authorDisplayName: string;
};
export type PreparationWrite = {
  title: string; assigneeMembershipId: string | null; dueKind: 'MEETING_START' | 'FIXED'; fixedDueAt: string | null;
};
export type Preparation = PreparationWrite & { id: string; dueAt: string | null; version: number };
export type Availability = { membershipId: string; candidateTimes: string[]; updatedAt: string };
export type AttendanceStatus = 'PRESENT' | 'ABSENT' | 'UNKNOWN';
export type AttendanceEntry = { membershipId: string; status: AttendanceStatus };
export type Attendance = { version: number; entries: AttendanceEntry[]; confirmedAt: string | null };
export type MinutesFields = {
  title: string; templateMaterialId: string | null; notes: string; decision: string;
  assigneeMembershipId: string | null; dueAt: string | null; nextStartsAt: string | null;
};
export type MinutesDraft = { id: string; version: number; content: { fields: MinutesFields; templateTitle: string | null } };
export type MinutesPublication = {
  id: string; meetingId: string; draftId: string; draftVersion: number; title: string; publishedAt: string;
  blocks: { title: string; body: string; speakerNotes: string | null }[];
};
export type MeetingDetail = {
  meeting: Meeting;
  materials: Material[];
  preparations: Preparation[];
  reminderEnabled: boolean;
};
export type MeetingWrite = {
  title: string; startsAt: string | null; callUrl: string | null; preparations: PreparationWrite[];
};
export type ScheduleWrite = Pick<MeetingWrite, 'startsAt' | 'callUrl'> & { expectedVersion: number };
export type FinalizeWrite = {
  expectedVersion: number; summary: string; nextMeeting: MeetingWrite & { materialIds: string[] };
};
type FinalizeResult = { meeting: Meeting; nextMeeting: Meeting };

const meetingsPath = (teamId: string) => teamApiPath(teamId) + '/meetings';
const detailPath = (teamId: string, meetingId: string) => meetingsPath(teamId) + '/' + encodeURIComponent(meetingId);
const materialsPath = (teamId: string) => teamApiPath(teamId) + '/materials';

export const meetingStatus = {
  UNSCHEDULED: '일정 미정', SCHEDULED: '예정', COMPLETED: '마무리 완료', CANCELED: '취소',
} satisfies Record<MeetingStatus, string>;
export const materialKinds = { TEMPLATE: '양식', DECISION: '결정', REFERENCE: '참고' } satisfies Record<MaterialKind, string>;
export const isOpenMeeting = (meeting: Meeting) => meeting.status === 'UNSCHEDULED' || meeting.status === 'SCHEDULED';
export const hasErrorStatus = (error: unknown, ...codes: number[]) => error instanceof TeamApiError && codes.includes(error.status);
export const isUncertainWrite = (error: unknown) => !(error instanceof TeamApiError) || error.status >= 500;

export function meetingError(error: unknown) {
  if (error instanceof TeamApiError) {
    switch (error.code) {
      case 'VERSION_CONFLICT': return '다른 화면에서 회차가 변경됐어요. 최신 상태를 확인해 주세요.';
      case 'IDEMPOTENCY_KEY_REUSED': return '이 요청으로 저장한 내용이 달라요. 먼저 저장 결과를 확인해 주세요.';
      case 'ACTIVE_MEETING_EXISTS': return '이미 열린 회차가 있어요. 저장 결과를 확인해 주세요.';
      case 'INVALID_MEETING_STATE': return '회차가 마무리됐거나 취소됐어요. 최신 상태를 확인해 주세요.';
    }
  }
  return teamErrorMessage(error);
}

export function getMeetings(teamId: string, signal: AbortSignal) {
  return readTeamJson<{ current: Meeting | null; recent: Meeting[] }>(meetingsPath(teamId), signal);
}

export function getMeeting(teamId: string, meetingId: string, signal: AbortSignal) {
  return readTeamJson<MeetingDetail>(detailPath(teamId, meetingId), signal);
}

export async function setMeetingReminder(teamId: string, meetingId: string, accountId: string,
    enabled: boolean, signal: AbortSignal) {
  const response = await write(detailPath(teamId, meetingId) + '/reminder', accountId, signal, {
    method: 'PUT', body: JSON.stringify({ enabled }),
  });
  const saved = await response.json();
  if (typeof saved?.enabled !== 'boolean') throw new Error('Invalid reminder response.');
  return saved.enabled as boolean;
}

export function getMaterials(teamId: string, signal: AbortSignal) {
  return readTeamJson<{ items: Material[] }>(materialsPath(teamId), signal);
}

async function send<T>(path: string, accountId: string, signal: AbortSignal, method: 'POST' | 'PUT',
    body: unknown, key?: string): Promise<T> {
  return (await write(path, accountId, signal, {
    method, body: JSON.stringify(body), headers: key ? { 'Idempotency-Key': key } : undefined,
  })).json();
}

export const createMeeting = (teamId: string, actor: string, body: MeetingWrite, signal: AbortSignal) =>
  send<Meeting>(meetingsPath(teamId), actor, signal, 'POST', body);
export const updateSchedule = (teamId: string, meetingId: string, actor: string, body: ScheduleWrite, signal: AbortSignal) =>
  send<Meeting>(detailPath(teamId, meetingId) + '/schedule', actor, signal, 'PUT', body);
export const cancelMeeting = (teamId: string, meetingId: string, actor: string, version: number, signal: AbortSignal) =>
  send<Meeting>(detailPath(teamId, meetingId) + '/cancel', actor, signal, 'POST', { expectedVersion: version });
export const addPreparation = (teamId: string, meetingId: string, actor: string, body: PreparationWrite, key: string, signal: AbortSignal) =>
  send<Preparation>(detailPath(teamId, meetingId) + '/preparations', actor, signal, 'POST', body, key);
export const editPreparation = (teamId: string, meetingId: string, id: string, actor: string,
    body: PreparationWrite & { expectedVersion: number }, signal: AbortSignal) =>
  send<Preparation>(detailPath(teamId, meetingId) + '/preparations/' + encodeURIComponent(id), actor, signal, 'PUT', body);
export const revokePreparation = (teamId: string, meetingId: string, id: string, actor: string, version: number, signal: AbortSignal) =>
  write(detailPath(teamId, meetingId) + '/preparations/' + encodeURIComponent(id) + '?expectedVersion=' + version,
    actor, signal, { method: 'DELETE' });
export const getAvailability = (teamId: string, meetingId: string, signal: AbortSignal) =>
  readTeamJson<{ items: Availability[] }>(detailPath(teamId, meetingId) + '/availability', signal);
export const setAvailability = (teamId: string, meetingId: string, actor: string, candidateTimes: string[], signal: AbortSignal) =>
  send<Availability>(detailPath(teamId, meetingId) + '/availability/me', actor, signal, 'PUT', { candidateTimes });
export const getAttendance = (teamId: string, meetingId: string, signal: AbortSignal) =>
  readTeamJson<Attendance>(detailPath(teamId, meetingId) + '/attendance', signal);
export const setAttendance = (teamId: string, meetingId: string, actor: string,
    body: { entries: AttendanceEntry[]; expectedVersion: number; confirmed: boolean }, signal: AbortSignal) =>
  send<Attendance>(detailPath(teamId, meetingId) + '/attendance', actor, signal, 'PUT', body);
export const getMinutesDraft = (teamId: string, meetingId: string, signal: AbortSignal) =>
  readTeamJson<{ draft: MinutesDraft | null }>(detailPath(teamId, meetingId) + '/minutes/draft', signal);
export const saveMinutesDraft = (teamId: string, meetingId: string, actor: string,
    body: MinutesFields & { expectedVersion: number }, signal: AbortSignal) =>
  send<MinutesDraft>(detailPath(teamId, meetingId) + '/minutes/draft', actor, signal, 'PUT', body);
export async function getMinutes(teamId: string, meetingId: string, signal: AbortSignal) {
  try {
    return await readTeamJson<MinutesPublication>(detailPath(teamId, meetingId) + '/minutes', signal);
  } catch (error) {
    if (hasErrorStatus(error, 404)) return null;
    throw error;
  }
}
export const getMinutesById = (teamId: string, meetingId: string, publicationId: string, signal: AbortSignal) =>
  readTeamJson<MinutesPublication>(detailPath(teamId, meetingId) + '/minutes/' + encodeURIComponent(publicationId), signal);
export const publishMinutes = (teamId: string, meetingId: string, actor: string, draft: MinutesDraft, notifyAbsent: boolean,
    key: string, signal: AbortSignal) =>
  send<MinutesPublication>(detailPath(teamId, meetingId) + '/minutes', actor, signal, 'POST',
    { draftId: draft.id, expectedDraftVersion: draft.version, notifyAbsent }, key);
export const addMaterial = (teamId: string, meetingId: string, actor: string, body: MaterialWrite, key: string, signal: AbortSignal) =>
  send<Material>(detailPath(teamId, meetingId) + '/materials', actor, signal, 'POST', body, key);
export const finalizeMeeting = (teamId: string, meetingId: string, actor: string, body: FinalizeWrite, key: string, signal: AbortSignal) =>
  send<FinalizeResult>(detailPath(teamId, meetingId) + '/finalize', actor, signal, 'POST', body, key);
export const revokeMaterial = (teamId: string, materialId: string, actor: string, signal: AbortSignal) =>
  write(materialsPath(teamId) + '/' + encodeURIComponent(materialId), actor, signal, { method: 'DELETE' });
