import { readTeamJson, write } from '../../shared/api/http';
import type { PersonalTask } from './todayApi';
import type { Reader } from './openingPanels';

export type RoutineItem = {
  id: string | null; title: string; repeat: 'DAILY' | 'WEEKDAYS'; startsLocalTime: string | null; quantity: string | null;
  remindAtStart?: boolean;
};
export type RoutineTemplate = { id: string; title: string; items: RoutineItem[]; version: number; isDefault: boolean };
export type RoutineEntry = {
  id: string; title: string; position: number; status: 'PENDING' | 'DONE' | 'SKIPPED'; version: number;
  startsLocalTime: string | null; quantity: string | null; progressMemo: string | null; recentDate: string | null; recentMemo: string | null;
};
export type RoutineDay = { date: string; templateId: string | null; entries: RoutineEntry[] };
export type Reflection = { note: string | null; targetDate: string; movedTaskIds: string[]; scheduleIds: string[]; movedTasks: {title: string; targetDate: string}[] };
export type ReflectionView = { reflection: Reflection | null; candidates: PersonalTask[] };
export type Week = { days: { date: string; planned: number; completed: number; routineCompleted: number }[] };

const planner = '/api/planner';
const days = (date: string) => `${planner}/days/${date}`;
const reflectionPath = (date: string) => `${planner}/reflections/${date}`;

async function save<T>(path: string, method: string, body: unknown, owner: string, signal: AbortSignal, key?: string): Promise<T> {
  return (await write(planner + path, owner, signal, { method, body: JSON.stringify(body),
    headers: key ? { 'Idempotency-Key': key } : undefined })).json();
}

const getTemplates = (signal: AbortSignal, owner: string) =>
  readTeamJson<{ items: RoutineTemplate[] }>(planner + '/routine-templates', signal, owner);

export async function getRoutineWithTemplates(date: string, owner: string, signal: AbortSignal, panel?: Reader) {
  const read = () => readTeamJson<RoutineDay & { templates?: RoutineTemplate[] }>(
    days(date) + '/routine?includeTemplates=1', signal, owner);
  const response = await (panel ? panel('routine', signal, read, date, owner) : read());
  if (signal.aborted) throw new DOMException('Cancelled', 'AbortError');
  if (response.date !== date || !Array.isArray(response.entries)) throw new Error('Invalid routine day');
  // Only a successful older day response omits this field. An empty array is
  // complete, and a malformed or failed response never triggers another read.
  const { templates, ...day } = response;
  const items = Object.hasOwn(response, 'templates') ? templates : (await getTemplates(signal, owner)).items;
  if (signal.aborted) throw new DOMException('Cancelled', 'AbortError');
  if (!Array.isArray(items)) throw new Error('Invalid routine templates');
  return { day, templates: items };
}
export const getReflection = (date: string, signal: AbortSignal) => readTeamJson<ReflectionView>(reflectionPath(date) + '/candidates', signal);
export const getWeek = (date: string, signal: AbortSignal) => readTeamJson<Week>(planner + '/weeks/' + date, signal);
export const createTemplate = (owner: string, title: string, items: RoutineItem[], key: string, signal: AbortSignal) =>
  save<RoutineTemplate>('/routine-templates', 'POST', { title, items }, owner, signal, key);
export const updateRoutineReminder = (owner: string, template: RoutineTemplate, item: RoutineItem, signal: AbortSignal) =>
  save<RoutineTemplate>('/routine-templates/' + template.id + '/items/' + item.id + '/reminder', 'PUT', {
    startsLocalTime: item.startsLocalTime, remindAtStart: !!item.remindAtStart, expectedVersion: template.version,
  }, owner, signal);
export const chooseDefault = (owner: string, templateId: string | null, signal: AbortSignal) =>
  save('/routine-default', 'PUT', { templateId }, owner, signal);
export const prepareRoutine = (owner: string, date: string, templateId: string | null, signal: AbortSignal) =>
  save<RoutineDay>(`/days/${date}/routine`, 'PUT', { templateId }, owner, signal);
export const updateRoutine = (owner: string, date: string, entry: RoutineEntry,
    changes: Partial<Pick<RoutineEntry, 'position' | 'quantity' | 'progressMemo' | 'status'>>, signal: AbortSignal) =>
  save<RoutineEntry>(`/days/${date}/routine-entries/${entry.id}`, 'PATCH', { ...changes, expectedVersion: entry.version }, owner, signal);
export const saveReflection = (owner: string, date: string, body: {
  note: string | null; targetDate: string; scheduleIds: string[]; moveTasks: { taskId: string; expectedVersion: number }[];
}, key: string, signal: AbortSignal) => save<Reflection>(`/reflections/${date}`, 'PUT', body, owner, signal, key);
