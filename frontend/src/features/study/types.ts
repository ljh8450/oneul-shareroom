export type StudyGoal = { daily: number; minutes: Record<string, number>; version: number };

export type StudyMe = {
  date: string;
  now: string;
  goal: StudyGoal;
  // Seconds, from six days ago through today in Asia/Seoul.
  week: number[];
  // Lifetime seconds for this account only, independent of the seven visible dates.
  focusSeconds: number;
  taskSeconds: Record<string, number>;
  session: { id: string; minutes: number; remainingSeconds: number; paused: boolean; taskId: string | null } | null;
};

export type ShareMode = 'PRIVATE' | 'STATUS' | 'TIME' | 'BOTH';
export type StudySharing = { mode: ShareMode; friendIds: string[] };
export type StudyFriend = {
  id: string;
  displayName: string;
  note: string | null;
  mode: ShareMode;
  status: 'FOCUS' | 'BREAK' | 'IDLE' | null;
  elapsedSeconds: number | null;
  // A missing grant or day is never treated as a zero-minute record.
  week: (number | null)[] | null;
  overlapWeek: (number | null)[] | null;
};
export type StudyBoard = StudyMe & { friends: StudyFriend[]; sharing: StudySharing };
