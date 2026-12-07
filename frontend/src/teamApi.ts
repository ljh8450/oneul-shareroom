import { readAccount, readCsrfToken, sessionRequest } from './session';

export type TeamRole = 'LEADER' | 'MEMBER';
export type Team = { id: string; name: string; role: TeamRole };
export type TeamMember = { membershipId: string; accountId: string; displayName: string; role: TeamRole };
export type TeamDetail = { team: Team; members: TeamMember[]; activeInvitationId: string | null };
export type IssuedInvite = { id: string; inviteUrl: string; expiresAt: string };

export class TeamApiError extends Error {
  constructor(readonly status: number, readonly code: string, readonly requestId?: string) {
    super('Team request failed.');
  }
}

export function teamErrorMessage(error: unknown): string {
  if (error instanceof TeamApiError) {
    if (error.requestId) return '저장 결과를 확인해 주세요. 고객지원에서 요청 번호로 장애 처리 상태를 조회할 수 있어요. 요청 번호 ' + error.requestId;
    switch (error.code) {
      case 'VALIDATION_FAILED': return '입력값을 확인해 주세요.';
      case 'FILE_TYPE_UNSUPPORTED': return '파일 형식을 확인해 주세요. 캡처는 PNG 또는 JPEG로 올릴 수 있어요.';
      case 'FILE_TOO_LARGE': return '첨부 파일은 10 MiB까지 올릴 수 있어요.';
      case 'DRAFT_SOURCE_UNAVAILABLE': return '접근할 수 없는 참고 자료나 양식이 있어요. 선택을 확인해 주세요.';
      case 'CSRF_INVALID': return '요청을 확인하지 못했어요. 다시 시도해 주세요.';
      case 'FORBIDDEN': return '이 작업을 할 권한이 없어요.';
      case 'ENTITLEMENT_REQUIRED': return '현재 팀 이용 범위에서 사용할 수 없어요.';
      case 'NOT_FOUND': return '팀이나 항목을 열 수 없어요.';
      case 'IDEMPOTENCY_KEY_REUSED': return '이전 요청과 이름이 달라요. 팀 목록을 확인해 주세요.';
      case 'INVITE_USED': return '이미 사용한 초대예요. 팀장에게 새 초대를 요청해 주세요.';
      case 'LEADER_REQUIRED': return '팀에는 팀장이 한 명 필요해요.';
      case 'VERSION_CONFLICT': return '팀 정보가 바뀌었어요. 최신 멤버 목록을 확인해 주세요.';
      case 'ATTENDANCE_NOT_CONFIRMED': return '참석 상태를 확정한 뒤 불참 안내를 보낼 수 있어요.';
      case 'NOTICE_ALREADY_PUBLISHED': return '이미 발송된 공지예요.';
      case 'SUPPORT_TICKET_CLOSED': return '이미 완료된 문의예요. 문의 상태를 다시 확인해 주세요.';
      case 'DELIVERY_NOT_RETRYABLE': return '현재 발송 상태에서는 다시 보낼 수 없어요. 실행 이력을 확인해 주세요.';
      case 'REVIEW_NOT_READY': return '관련 회차에서 요청된 참석이나 회의록을 먼저 확정해 주세요.';
      case 'INCIDENT_STATE_CONFLICT': return '장애 상태를 다시 확인해 주세요. 외부 감시가 계속 실패하면 복구 기록을 기다려야 해요.';
      case 'PLANNER_VERSION_CONFLICT': return '다른 기기에서 이 할 일을 바꿨어요. 최신 값을 확인해 주세요.';
      case 'INVITE_UNAVAILABLE': return '초대가 만료됐거나 취소됐어요. 팀장에게 새 초대를 요청해 주세요.';
    }
  }
  return '연결을 확인하고 다시 시도해 주세요.';
}

async function checked(response: Response): Promise<Response> {
  if (response.ok) return response;
  const error = await response.json().catch(() => null);
  throw new TeamApiError(response.status, typeof error?.code === 'string' ? error.code : '', response.headers.get('X-Meeting-Failure-Reference') ?? undefined);
}

export async function write(path: string, accountId: string, signal: AbortSignal, options: RequestInit) {
  const token = await readCsrfToken(signal);
  if (!token || (await readAccount(signal))?.id !== accountId) {
    throw new TeamApiError(401, 'AUTH_REQUIRED');
  }

  const headers = new Headers(options.headers);
  headers.set('X-CSRF-TOKEN', token);
  if (typeof options.body === 'string' && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json');
  // If the account changes after the check, its session cannot use this token.
  return checked(await sessionRequest(path, signal, { ...options, headers }));
}

export function teamApiPath(teamId: string) {
  return '/api/teams/' + encodeURIComponent(teamId);
}

export async function readTeamJson<T>(path: string, signal: AbortSignal): Promise<T> {
  return (await checked(await sessionRequest(path, signal))).json();
}

export async function readTeamFile(path: string, signal: AbortSignal) {
  return (await checked(await sessionRequest(path, signal))).blob();
}

export async function listTeams(signal: AbortSignal): Promise<{ items: Team[] }> {
  return (await checked(await sessionRequest('/api/teams', signal))).json();
}

export async function getTeam(teamId: string, signal: AbortSignal): Promise<TeamDetail> {
  return (await checked(await sessionRequest(teamApiPath(teamId), signal))).json();
}

export async function createTeam(accountId: string, name: string, key: string, signal: AbortSignal): Promise<Team> {
  return (await write('/api/teams', accountId, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ name }),
  })).json();
}

export async function changeTeamName(accountId: string, teamId: string, name: string, signal: AbortSignal): Promise<Team> {
  return (await write(teamApiPath(teamId), accountId, signal, {
    method: 'PATCH', body: JSON.stringify({ name }),
  })).json();
}

export async function transferTeamLeader(accountId: string, teamId: string, membershipId: string,
    key: string, signal: AbortSignal): Promise<TeamDetail> {
  return (await write(teamApiPath(teamId) + '/leadership/transfer', accountId, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ membershipId }),
  })).json();
}

export async function issueInvite(accountId: string, teamId: string, signal: AbortSignal): Promise<IssuedInvite> {
  return (await write(teamApiPath(teamId) + '/invitations', accountId, signal, { method: 'POST' })).json();
}

export async function revokeInvite(accountId: string, teamId: string, invitationId: string, signal: AbortSignal) {
  await write(teamApiPath(teamId) + '/invitations/' + encodeURIComponent(invitationId), accountId, signal, { method: 'DELETE' });
}

export async function acceptInvite(accountId: string, token: string, signal: AbortSignal): Promise<Team> {
  return (await write('/api/invitations/accept', accountId, signal, {
    method: 'POST', body: JSON.stringify({ token }),
  })).json();
}

export async function revokeMember(accountId: string, teamId: string, memberId: string, signal: AbortSignal) {
  await write(teamApiPath(teamId) + '/members/' + encodeURIComponent(memberId), accountId, signal, { method: 'DELETE' });
}
