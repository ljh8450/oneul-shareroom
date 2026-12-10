import { readTeamJson, write } from './shared/api/http';
import { teamApiPath } from './features/team/teamApi';

export const plans = { FREE: '무료', PAID: '유료', PILOT: '파일럿' };
type Plan = keyof typeof plans;
export type PlanSettings = {
  plan: Plan; validUntil: string | null; historyDepth: number | null;
  searchEnabled: boolean; versionHistoryEnabled: boolean; auditHistoryEnabled: boolean; metricsEnabled: boolean;
};
export type TeamEntitlement = PlanSettings & { teamId: string; configuredPlan: Plan; expired: boolean };
type OperatorPlan = { configured: PlanSettings | null; effective: TeamEntitlement };
type TeamOption = { teamId: string; name: string };
export type AuditChange = { id: string; kind: string; actorName: string | null; occurredAt: string; meetingId: string | null;
  before: PlanSettings | null; after: PlanSettings | null; previousName: string | null; newName: string | null };
type Page<T> = { items: T[]; nextCursor: string | null };
type UsageCount = { metric: string; date: string; count: number };
const operatorPath = (teamId: string) => '/api/operator/teams/' + encodeURIComponent(teamId) + '/entitlement';

export const getEntitlement = (teamId: string, signal: AbortSignal) =>
  readTeamJson<TeamEntitlement>(teamApiPath(teamId) + '/entitlement', signal);
export const getOperatorTeams = (signal: AbortSignal) =>
  readTeamJson<{ items: TeamOption[] }>('/api/operator/entitlements', signal);
export const getOperatorPlan = (teamId: string, signal: AbortSignal) =>
  readTeamJson<OperatorPlan>(operatorPath(teamId), signal);
export const getAudit = (teamId: string, cursor: string | null, signal: AbortSignal) =>
  readTeamJson<Page<AuditChange>>(teamApiPath(teamId) + '/audit' + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), signal);
export const getUsage = (teamId: string, from: string, to: string, signal: AbortSignal) => {
  const params = new URLSearchParams({ teamId });
  if (from) params.set('from', from);
  if (to) params.set('to', to);
  return readTeamJson<{ items: UsageCount[] }>('/api/operator/usage?' + params, signal);
};
export async function setOperatorPlan(teamId: string, accountId: string, settings: PlanSettings,
    signal: AbortSignal): Promise<TeamEntitlement> {
  return (await write(operatorPath(teamId), accountId, signal, {
    method: 'PUT', body: JSON.stringify(settings),
  })).json();
}

export function recordUsage(accountId: string, kind: 'TODAY_OPENED' | 'SOURCE_OPENED' | 'PREPARATION_STARTED',
    teamId: string | null, meetingId: string | null) {
  void write('/api/usage/events', accountId, AbortSignal.timeout(5000), {
    method: 'POST', body: JSON.stringify({ eventId: crypto.randomUUID(), kind, teamId, meetingId }),
  }).catch(() => {});
}
