import { TeamApiError } from '../../shared/api/http';
import { listTeams } from './teamApi';

// Scope labels to one list response. Never reuse a previous account's directory.
export async function teamLabels(signal: AbortSignal) {
  try {
    const { items } = await listTeams(signal);
    const names = new Set<string>();
    const duplicates = new Set<string>();
    for (const { name } of items) {
      if (names.has(name)) duplicates.add(name);
      names.add(name);
    }
    return new Map(items.map(({ id, name }) =>
      [id, duplicates.has(name) ? name + ' (같은 이름의 팀이 있어요)' : name]));
  } catch (error) {
    if (signal.aborted || (error instanceof TeamApiError && error.status === 401)) throw error;
    return new Map<string, string>();
  }
}
