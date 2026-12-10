import { TeamApiError, teamErrorMessage } from '../api/http';

export function requestErrorMessage(error: unknown) {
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

export function RequestError({ error }: { error: unknown }) {
  return error != null ? <p className="team-message team-error" role="alert">{requestErrorMessage(error)}</p> : null;
}
