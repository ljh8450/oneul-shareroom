import { teamLabels } from '../team/teamLabels';
import { useCallback, useContext, useLayoutEffect, useRef, useState } from 'react';
import { TeamApiError } from '../../shared/api/http';
import { usePageQuery, useTeamAction, WorkspaceRefresh } from '../../shared/api/useTeamRequests';
import { getPersonalTask, getPlannerDay, getToday, getUnplannedPage, type PersonalTask, type Today } from './todayApi';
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
  const outside = Promise.all([...retained].map(id => readOutsideToday(id, signal)))
    .then(tasks => tasks.filter(task => task !== null));
  // A captured preparation may be the only team item on this date.
  const directory = today.meetings.length || today.tasks.some(task => task.source)
    ? teamLabels(signal)
    : outside.then(tasks => tasks.some(task => task.source) ? teamLabels(signal) : new Map<string, string>());
  const [extra, labels] = await Promise.all([outside, directory]);
  return { ...today, labels, extra, taskId, selectedDate: date };
}

export function useTodayPage(date: string | null, taskId: string | null, active: boolean, checkSession: () => void,
    revision: number, accountId: string, takeToday: TakeToday) {
  const editingIds = useRef(new Set<string>());
  const { workspaceRevision, checkingSession } = useContext(WorkspaceRefresh);
  const [pageRevision, setPageRevision] = useState(0);
  const confirm = useRef<{ day: Awaited<ReturnType<typeof readTodayPage>>; accountId: string;
    revision: number; workspaceRevision: number } | null>(null);
  const read = useCallback(async (signal: AbortSignal) => {
    const pending = confirm.current;
    confirm.current = null;
    if (pending && pending.accountId === accountId && !date && !taskId) {
      const page = await getUnplannedPage(null, signal, accountId);
      return { ...pending.day, unplannedTasks: page.items, unplannedNextCursor: page.nextCursor };
    }
    return readTodayPage(date, taskId, editingIds.current, signal, takeToday(accountId));
  }, [date, taskId, accountId, takeToday]);
  const query = usePageQuery(read, active, checkSession, true, revision + pageRevision);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error :
    query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const visible = active && !query.loading && data?.taskId === taskId && data.selectedDate === date && !error;
  const trackEditing = useCallback((id: string, editing: boolean) => {
    if (editing) editingIds.current.add(id);
    else editingIds.current.delete(id);
  }, []);

  const more = useTeamAction(checkSession);
  // Consume this handoff once, on the next query only. A simultaneous refresh, navigation or
  // write takes the full path. useTeamQuery aborts superseded reads and retries after a write.
  useLayoutEffect(() => {
    const pending = confirm.current;
    if (pending && (!active || checkingSession || pending.day !== data || pending.revision !== revision
        || pending.workspaceRevision !== workspaceRevision)) confirm.current = null;
  });
  function createdUnplanned(task: PersonalTask) {
    if (data && visible && !query.checking && !more.busy && !date && !taskId && !data.extra.length
        && !data.unplannedNextCursor && data.unplannedTasks.length < 20) {
      const items = [...data.unplannedTasks];
      // Display the committed row immediately. The server supplies the exact creation order and cursor.
      const done = items.findIndex(item => item.completedAt);
      if (!items.some(item => item.id === task.id)) items.splice(done < 0 ? items.length : done, 0, task);
      const day = { ...data, unplannedTasks: items };
      confirm.current = { day, accountId, revision, workspaceRevision };
      query.update(previous => previous === data ? day : previous);
    }
    setPageRevision(value => value + 1);
  }

  function loadMore() {
    const cursor = data?.unplannedNextCursor;
    if (!cursor || !data) return;
    void more.run(async signal => {
      const page = await getUnplannedPage(cursor, signal, accountId);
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

  return { query, data, error, visible, trackEditing, more, loadMore, createdUnplanned };
}
