import type { CatalogPage } from './catalogApi';
import { readTeamJson, write } from './shared/api/http';
import { teamApiPath } from './features/team/teamApi';

export type DraftKind = 'AGENDA' | 'PRESENTATION';
export type DraftPurpose = 'STUDY' | 'PROJECT';
export type DraftRole = 'FACILITATOR' | 'PRESENTER';
export type Interview = { role: DraftRole; topic: string; message: string; evidence: string };
export type DraftBlock = { title: string; body: string; speakerNotes: string | null };
export type DraftSelection = { templateVersionId: string | null; sourceMaterialIds: string[]; sourceFileIds: string[] };
export type DraftSource = { kind: 'MATERIAL' | 'FILE'; id: string; title: string; meetingId: string; version: number | null };
export type DraftTemplate = { templateId: string; versionId: string; title: string; number: number };
export type Draft = DraftSelection & {
  id: string; kind: DraftKind; meetingPurpose: DraftPurpose; title: string; authorMembershipId: string;
  blocks: DraftBlock[]; template: DraftTemplate | null; sources: DraftSource[];
  role: DraftRole | null; interview: Interview | null; visibility: 'AUTHOR' | 'TEAM'; version: number;
  sharedVersion: number | null;
};
export type DraftCreate = DraftSelection & { kind: DraftKind; title: string; meetingPurpose: DraftPurpose; interview: Interview | null };
export type DraftUpdate = Partial<DraftSelection> & {
  title: string; blocks: DraftBlock[]; interview: Interview | null; expectedVersion: number;
};

const draftsPath = (teamId: string, meetingId: string) => teamApiPath(teamId) + '/meetings/' + encodeURIComponent(meetingId) + '/drafts';
const draftPath = (teamId: string, meetingId: string, id: string) => draftsPath(teamId, meetingId) + '/' + encodeURIComponent(id);

export const getDrafts = (teamId: string, meetingId: string, cursor: string | null, signal: AbortSignal) =>
  readTeamJson<CatalogPage<Draft>>(draftsPath(teamId, meetingId) + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), signal);
export const getDraft = (teamId: string, meetingId: string, id: string, signal: AbortSignal, sharedOnly = false) =>
  readTeamJson<Draft>(draftPath(teamId, meetingId, id) + (sharedOnly ? '?view=TEAM' : ''), signal);

async function save(path: string, accountId: string, signal: AbortSignal, method: 'POST' | 'PUT', body: unknown, key?: string) {
  const response = await write(path, accountId, signal, {
    method, body: JSON.stringify(body), headers: key ? { 'Idempotency-Key': key } : undefined,
  });
  return response.json() as Promise<Draft>;
}

export const createDraft = (teamId: string, meetingId: string, accountId: string, body: DraftCreate, key: string, signal: AbortSignal) =>
  save(draftsPath(teamId, meetingId), accountId, signal, 'POST', body, key);
export const updateDraft = (teamId: string, meetingId: string, accountId: string, id: string, body: DraftUpdate, signal: AbortSignal) =>
  save(draftPath(teamId, meetingId, id), accountId, signal, 'PUT', body);
export const rebuildDraft = (teamId: string, meetingId: string, accountId: string, id: string, version: number, key: string, signal: AbortSignal) =>
  save(draftPath(teamId, meetingId, id) + '/build', accountId, signal, 'POST', { expectedVersion: version }, key);
export const shareDraft = (teamId: string, meetingId: string, accountId: string, id: string, version: number, signal: AbortSignal) =>
  save(draftPath(teamId, meetingId, id) + '/share', accountId, signal, 'PUT', { expectedVersion: version });
