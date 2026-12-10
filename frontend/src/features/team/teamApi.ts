import { readTeamJson, write } from '../../shared/api/http';

export type TeamRole = 'LEADER' | 'MEMBER';
export type Team = { id: string; name: string; role: TeamRole };
export type TeamMember = { membershipId: string; accountId: string; displayName: string; role: TeamRole };
export type TeamDetail = { team: Team; members: TeamMember[]; activeInvitationId: string | null };
export type IssuedInvite = { id: string; inviteUrl: string; expiresAt: string };

export function teamApiPath(teamId: string) {
  return '/api/teams/' + encodeURIComponent(teamId);
}

export async function listTeams(signal: AbortSignal): Promise<{ items: Team[] }> {
  return readTeamJson('/api/teams', signal);
}

export async function getTeam(teamId: string, signal: AbortSignal): Promise<TeamDetail> {
  return readTeamJson(teamApiPath(teamId), signal);
}

export async function createTeam(accountId: string, name: string, key: string, signal: AbortSignal): Promise<Team> {
  return (await write('/api/teams', accountId, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ name }),
  })).json();
}

export async function changeTeamName(accountId: string, teamId: string, name: string, signal: AbortSignal): Promise<Team> {
  return (await write(teamApiPath(teamId), accountId, signal, {
    method: 'PATCH', body: JSON.stringify({ name }),
  })).json();
}

export async function transferTeamLeader(accountId: string, teamId: string, membershipId: string,
    key: string, signal: AbortSignal): Promise<TeamDetail> {
  return (await write(teamApiPath(teamId) + '/leadership/transfer', accountId, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ membershipId }),
  })).json();
}

export async function issueInvite(accountId: string, teamId: string, signal: AbortSignal): Promise<IssuedInvite> {
  return (await write(teamApiPath(teamId) + '/invitations', accountId, signal, { method: 'POST' })).json();
}

export async function revokeInvite(accountId: string, teamId: string, invitationId: string, signal: AbortSignal) {
  await write(teamApiPath(teamId) + '/invitations/' + encodeURIComponent(invitationId), accountId, signal, { method: 'DELETE' });
}

export async function acceptInvite(accountId: string, token: string, signal: AbortSignal): Promise<Team> {
  return (await write('/api/invitations/accept', accountId, signal, {
    method: 'POST', body: JSON.stringify({ token }),
  })).json();
}

export async function revokeMember(accountId: string, teamId: string, memberId: string, signal: AbortSignal) {
  await write(teamApiPath(teamId) + '/members/' + encodeURIComponent(memberId), accountId, signal, { method: 'DELETE' });
}
