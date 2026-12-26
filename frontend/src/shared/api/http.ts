import { clearWriteToken, sessionRequest, writeToken } from './session';

export class TeamApiError extends Error {
  constructor(readonly status: number, readonly code: string, readonly requestId?: string,
    readonly retrySeconds?: number) {
    super('Team request failed.');
  }
}

export function teamErrorMessage(error: unknown): string {
  if (error instanceof TeamApiError) {
    if (error.requestId) return '저장 결과를 확인해 주세요. 고객지원에서 요청 번호로 장애 처리 상태를 조회할 수 있어요. 요청 번호 ' + error.requestId;
    switch (error.code) {
      case 'AI_PAUSED': return error.retrySeconds
        ? `AI 기능을 점검하고 있어요. ${error.retrySeconds}초 후 다시 시도해 주세요.`
        : 'AI 기능을 점검하고 있어요. 잠시 후 다시 시도해 주세요.';
      case 'RATE_LIMITED': return error.retrySeconds
        ? `요청이 많아요. ${error.retrySeconds}초 후 다시 시도해 주세요.`
        : '요청이 많아요. 잠시 후 다시 시도해 주세요.';
      case 'VALIDATION_FAILED': return '입력값을 확인해 주세요.';
      case 'FILE_TYPE_UNSUPPORTED': return '파일 형식과 내용을 확인해 주세요. 암호나 매크로가 있는 문서는 제한돼요. 캡처는 PNG 또는 JPEG로 올릴 수 있어요.';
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
  const wait = Number(response.headers.get('Retry-After'));
  throw new TeamApiError(response.status, typeof error?.code === 'string' ? error.code : '',
    response.headers.get('X-Meeting-Failure-Reference') ?? undefined,
    Number.isSafeInteger(wait) && wait > 0 ? wait : undefined);
}

export async function write(path: string, accountId: string, signal: AbortSignal, options: RequestInit) {
  const token = await writeToken(accountId, signal);
  if (!token) {
    throw new TeamApiError(401, 'AUTH_REQUIRED');
  }

  const headers = new Headers(options.headers);
  headers.set('X-Expected-Account', accountId);
  headers.set('X-CSRF-TOKEN', token);
  if (typeof options.body === 'string' && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json');
  // Never replay a mutation after a cookie change or ambiguous transport error.
  const response = await sessionRequest(path, signal, { ...options, headers });
  if (response.status === 401 || response.status === 403) clearWriteToken();
  return checked(response);
}

export async function readTeamJson<T>(path: string, signal: AbortSignal, expectedAccount?: string): Promise<T> {
  const options = expectedAccount ? { headers: { 'X-Expected-Account': expectedAccount } } : undefined;
  return (await checked(await sessionRequest(path, signal, options))).json();
}

// The server rechecks the actor and the exact displayed fields on every GET.
// Never infer a match from a bodyless response, a failure or a browser cache.
export async function refreshView<T>(path: string, signal: AbortSignal, account: string,
    previous: T | undefined, version: (value: T) => string): Promise<T> {
  const headers = new Headers({ 'X-Expected-Account': account });
  if (previous !== undefined) headers.set('X-Current-View', version(previous));
  const response = await checked(await sessionRequest(path, signal, { headers }));
  if (response.status === 204) {
    if (previous === undefined || response.headers.get('X-Same-View') !== '1')
      throw new Error('Unconfirmed display response');
    return previous;
  }
  // Older servers ignore the hint and always return the complete view.
  return response.json();
}

export async function readTeamFile(path: string, signal: AbortSignal, tag?: string) {
  const response = await sessionRequest(path, signal, tag ? { headers: { 'If-None-Match': tag } } : {});
  if (response.status === 304 && tag && response.headers.get('ETag') === tag) return null;
  const bytes = await (await checked(response)).blob();
  return { bytes, tag: response.headers.get('ETag') };
}
