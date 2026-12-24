import { teamLabels } from '../team/teamLabels';
import { useCallback, useRef } from 'react';
import { TeamApiError } from '../../shared/api/http';
import { usePageQuery, useTeamAction } from '../../shared/api/useTeamRequests';
import { getPersonalTask, getPlannerDay, getToday, getUnplannedPage, type Today } from './todayApi';
import type { TakeToday } from './entry';

async function readOutsideToday(id: string, signal: AbortSignal) {
  try {
    return await getPersonalTask(id, signal);
  } catch (error) {
    if (error instanceof TeamApiError && error.status === 404) return null;
    throw error;
  }
}

async function readTodayPage(date: string | null, taskId: string | null, editingIds: Set<string>, signal: AbortSignal,
    initial?: Today) {
  const today = date ? await getPlannerDay(date, signal) : initial ?? await getToday(signal);
  const retained = new Set(editingIds);
  if (taskId) retained.add(taskId);
  for (const task of [...today.tasks, ...today.unplannedTasks]) retained.delete(task.id);
  const [extra, labels] = await Promise.all([
    Promise.all([...retained].map(id => readOutsideToday(id, signal))),
    today.meetings.length ? teamLabels(signal) : new Map<string, string>(),
  ]);
  return { ...today, labels, extra: extra.filter(task => task !== null), taskId, selectedDate: date };
}

export function useTodayPage(date: string | null, taskId: string | null, active: boolean, checkSession: () => void,
    revision: number, accountId: string, takeToday: TakeToday) {
  const editingIds = useRef(new Set<string>());
  const read = useCallback((signal: AbortSignal) =>
    readTodayPage(date, taskId, editingIds.current, signal, takeToday(accountId)), [date, taskId, accountId, takeToday]);
  const query = usePageQuery(read, active, checkSession, true, revision);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const visible = active && !query.loading && data?.taskId === taskId && data.selectedDate === date && !error;
  const trackEditing = useCallback((id: string, editing: boolean) => {
    if (editing) editingIds.current.add(id);
    else editingIds.current.delete(id);
  }, []);

  const more = useTeamAction(checkSession);
  function loadMore() {
    const cursor = data?.unplannedNextCursor;
    if (!cursor || !data) return;
    void more.run(async signal => {
      const page = await getUnplannedPage(cursor, signal);
      if (signal.aborted) return;
      query.update(previous => {
        if (previous.selectedDate !== data.selectedDate || previous.unplannedNextCursor !== cursor) return previous;
        const tasks = new Map(previous.unplannedTasks.map(task => [task.id, task]));
        for (const task of page.items) {
          if ((tasks.get(task.id)?.version ?? -1) <= task.version) tasks.set(task.id, task);
        }
        return { ...previous, unplannedTasks: [...tasks.values()], unplannedNextCursor: page.nextCursor,
          extra: previous.extra.filter(task => !tasks.has(task.id)) };
      });
    });
  }

  return { query, data, error, visible, trackEditing, more, loadMore };
}
