import type { CatalogPage } from '../../shared/api/useCatalog';
import { readTeamJson, write } from '../../shared/api/http';
import { teamApiPath } from '../team/teamApi';

export type { CatalogPage } from '../../shared/api/useCatalog';
export type TemplateKind = 'STUDY_AGENDA' | 'PROJECT_AGENDA' | 'MINUTES' | 'PRESENTATION' | 'REFLECTION';
export type TeamTemplate = {
  id: string; title: string; kind: TemplateKind; version: number; archived: boolean; latestVersionId: string;
};
export type TemplateVersion = { id: string; number: number; title: string; body: string; createdAt: string };
export type TemplateSelection = { templateId: string; kind: TemplateKind; version: TemplateVersion };
export type FileKind = 'ATTACHMENT' | 'CAPTURE';
export type TrashedFile = {
  id: string; name: string; versionCount: number; revokedAt: string; expiresAt: string;
};
export type TaskTarget = { meetingId: string; preparationId: string } | { teamId: string; goalId: string };
export type FileTarget = { scope: 'PRIVATE' }
  | { scope: 'TEAM'; teamId: string; goalId?: string }
  | { scope: 'MEETING'; meetingId: string; preparationId?: string };
export type FileAsset = {
  contentTag?: string;
  id: string; rootFileId: string; version: number; name: string; contentType: string; size: number;
  scope: FileTarget['scope']; meetingId: string | null; kind: FileKind; sourceFileId: string | null;
  preparationId?: string | null; goalId?: string | null; taskTitle?: string | null; canRevise?: boolean;
  createdAt: string; canManage: boolean; latest: boolean;
};
export type HistoryKind = 'MEETING' | 'MATERIAL' | 'DECISION' | 'TEMPLATE';
export type HistoryHit = {
  kind: HistoryKind; id: string; title: string; meetingId: string | null; snippet: string | null;
  source: 'MEETING' | 'LINK' | 'MINUTES' | 'TEMPLATE' | 'FILE'; templateId: string | null;
  version: number | null;
};

const templatePath = (teamId: string, id: string) => teamApiPath(teamId) + '/templates/' + encodeURIComponent(id);
const meetingCatalog = (teamId: string, meetingId: string) =>
  teamApiPath(teamId) + '/meetings/' + encodeURIComponent(meetingId);

function page<T>(path: string, cursor: string | null, signal: AbortSignal, params = new URLSearchParams(),
    expectedAccount?: string) {
  if (cursor) params.set('cursor', cursor);
  const query = params.toString();
  return readTeamJson<CatalogPage<T>>(path + (query ? '?' + query : ''), signal, expectedAccount);
}

async function post<T>(path: string, actor: string, signal: AbortSignal, body: string | FormData, key: string): Promise<T> {
  return (await write(path, actor, signal, { method: 'POST', body, headers: { 'Idempotency-Key': key } })).json();
}

export const getTemplates = (teamId: string, cursor: string | null, signal: AbortSignal) =>
  page<TeamTemplate>(teamApiPath(teamId) + '/templates', cursor, signal);
export const getTemplateVersions = (teamId: string, id: string, cursor: string | null, signal: AbortSignal) =>
  page<TemplateVersion>(templatePath(teamId, id) + '/versions', cursor, signal);
export const getTemplateVersion = (teamId: string, id: string, versionId: string, signal: AbortSignal) =>
  readTeamJson<TemplateVersion>(templatePath(teamId, id) + '/versions/' + encodeURIComponent(versionId), signal);
export const createTemplate = (teamId: string, actor: string, body: { title: string; kind: TemplateKind; body: string },
    key: string, signal: AbortSignal) =>
  post<TeamTemplate>(teamApiPath(teamId) + '/templates', actor, signal, JSON.stringify(body), key);
export const reviseTemplate = (teamId: string, id: string, actor: string, body: { title: string; body: string; expectedVersion: number },
    key: string, signal: AbortSignal) =>
  post<TemplateVersion>(templatePath(teamId, id) + '/versions', actor, signal, JSON.stringify(body), key);
export const archiveTemplate = (teamId: string, template: TeamTemplate, actor: string, signal: AbortSignal) =>
  write(templatePath(teamId, template.id) + '?expectedVersion=' + template.version, actor, signal, { method: 'DELETE' });
export const getMeetingTemplates = (teamId: string, meetingId: string, cursor: string | null, signal: AbortSignal) =>
  page<TemplateSelection>(meetingCatalog(teamId, meetingId) + '/template-versions', cursor, signal);
export const selectTemplate = (teamId: string, meetingId: string, versionId: string, actor: string, signal: AbortSignal) =>
  write(meetingCatalog(teamId, meetingId) + '/template-versions/' + encodeURIComponent(versionId), actor, signal, { method: 'PUT' });

export function searchHistory(teamId: string, title: string, kind: HistoryKind | '', cursor: string | null, signal: AbortSignal) {
  const params = new URLSearchParams();
  if (title) params.set('q', title);
  if (kind) params.set('kind', kind);
  return page<HistoryHit>(teamApiPath(teamId) + '/history', cursor, signal, params);
}

export const getAttachments = (meetingId: string | null, cursor: string | null, signal: AbortSignal, expectedAccount?: string) =>
  page<FileAsset>('/api/files', cursor, signal, new URLSearchParams(meetingId ? { meetingId } : undefined), expectedAccount);
export function getTaskFiles(target: TaskTarget, cursor: string | null, signal: AbortSignal, expectedAccount: string) {
  const params = new URLSearchParams(target);
  if (cursor) params.set('cursor', cursor);
  return readTeamJson<CatalogPage<FileAsset> & { canUpload: boolean }>('/api/files?' + params, signal, expectedAccount);
}
export const getLatestTeamFiles = (teamId: string, cursor: string | null, signal: AbortSignal) =>
  page<FileAsset>(teamApiPath(teamId) + '/file-versions', cursor, signal);
const filePath = (id: string) => '/api/files/' + encodeURIComponent(id);
export const fileContent = (id: string) => filePath(id) + '/content';
export const revokeFile = (id: string, actor: string, signal: AbortSignal) =>
  write(filePath(id), actor, signal, { method: 'DELETE' });
export function fileTrashQuery(target: FileTarget) {
  const params = new URLSearchParams(target);
  params.delete('scope');
  return params.toString();
}
export function getFileTrash(query: string, cursor: string | null, signal: AbortSignal, actor: string) {
  const params = new URLSearchParams(query);
  if (cursor) params.set('cursor', cursor);
  return readTeamJson<CatalogPage<TrashedFile> & { serverTime: string }>(
    '/api/files/trash' + (params.size ? '?' + params : ''), signal, actor);
}
export const restoreFile = (file: TrashedFile, actor: string, signal: AbortSignal) =>
  write(filePath(file.id) + '/restore?revokedAt=' + encodeURIComponent(file.revokedAt), actor, signal, { method: 'POST' });
export const selectFile = (teamId: string, meetingId: string, id: string, actor: string, signal: AbortSignal) =>
  write(meetingCatalog(teamId, meetingId) + '/files/' + encodeURIComponent(id), actor, signal, { method: 'PUT' });

export async function uploadFile(file: File, target: FileTarget, kind: FileKind, sourceId: string | null,
    actor: string, key: string, signal: AbortSignal, reusePrivate = false) {
  const body = new FormData();
  body.set('file', file);
  for (const [key, value] of Object.entries(target)) body.set(key, value);
  body.set('kind', kind);
  const path = sourceId ? filePath(sourceId) + '/versions'
    : reusePrivate && target.scope === 'PRIVATE' ? '/api/files?reusePrivate=true' : '/api/files';
  const response = await write(path, actor, signal, { method: 'POST', body, headers: { 'Idempotency-Key': key } });
  const saved = await response.json() as FileAsset;
  const tag = response.headers.get('X-File-ETag');
  if (tag) saved.contentTag = tag;
  return { file: saved, created: response.status === 201 };
}
