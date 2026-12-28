export const kinds = { FRIEND: '공부 친구', TEAM: '스터디 팀' };
export const topics = { LANGUAGE: '외국어', CODING: '코딩', EXAM: '시험·자격증', CAREER: '취업', READING: '독서', GENERAL: '자유 공부' };
export const slots = { MORNING: '아침', AFTERNOON: '낮', EVENING: '저녁', FLEXIBLE: '시간 자유' };
export const rhythms = { DAILY: '매일', WEEKDAY: '평일', WEEKEND: '주말', WEEKLY: '주 1회' };
export const styles = { FOCUS: '함께 집중해요', CHECKIN: '공부를 인증해요', REVIEW: '같이 복습해요', QUESTION: '질문을 나눠요' };
export const intents = { ROUTINE: '공부 습관을 만들고 싶어요', MOTIVATION: '서로 응원하며 공부하고 싶어요', LEARN: '함께 배우고 싶어요' };
export const reasons = { SPAM: '광고·도배', IMPERSONATION: '사칭', UNSAFE: '위험한 행동' };
export const status = { PENDING: '승인 대기', APPROVED: '승인 완료', DECLINED: '거절됨', JOINED: '참여 완료' };

export type Draft = {
  kind: keyof typeof kinds;
  topic: keyof typeof topics;
  slot: keyof typeof slots;
  rhythm: keyof typeof rhythms;
  style: keyof typeof styles;
};
export type Post = Draft & { id: string; expiresAt: string };
export type Owned = { post: Post; teamName: string | null };
export type Application = {
  id: string; post: Post; intent: keyof typeof intents; status: keyof typeof status;
  displayName: string | null; teamName: string | null;
};
export type Block = { id: string; createdAt: string };
export type Board = {
  posts: Post[]; more: boolean; mine: Owned[]; received: Application[]; sent: Application[];
  teams: {id: string; name: string}[]; blocks: Block[];
};
export type Screen = { view: 'feed' | 'mine' | 'write' }
  | { view: 'apply' | 'safety' | 'close'; id: string }
  | { view: 'review' | 'join' | 'unblock'; id: string };

export const date = new Intl.DateTimeFormat('ko-KR', { month: 'short', day: 'numeric', timeZone: 'Asia/Seoul' });
export function ending(post: Post) { return date.format(new Date(post.expiresAt)) + ' 마감'; }
