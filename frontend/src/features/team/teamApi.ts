import { readTeamJson, write } from '../../shared/api/http';

export type TeamRole = 'LEADER' | 'MEMBER';
export type Team = { id: string; name: string; role: TeamRole };
export type TeamMember = { membershipId: string; accountId: string; displayName: string; role: TeamRole; positionLabel?: string | null };
export type TeamDetail = { team: Team; members: TeamMember[]; activeInvitationId: string | null;
  invitedFriendshipId?: string | null; invitedFriendName?: string | null };
export type IssuedInvite = { id: string; inviteUrl: string; expiresAt: string };

export function teamApiPath(teamId: string) {
  return '/api/teams/' + encodeURIComponent(teamId);
}

export async function listTeams(signal: AbortSignal): Promise<{ items: Team[] }> {
  return readTeamJson('/api/teams', signal);
}

export async function getTeam(teamId: string, signal: AbortSignal): Promise<TeamDetail> {
  return withMemberLabels(await readTeamJson<TeamDetail>(teamApiPath(teamId), signal));
}

// Use the same labels in membership, assignment, attendance and notice recipient pickers.
function withMemberLabels(detail: TeamDetail): TeamDetail {
  const { members } = detail;
  const labels = members.map(member => {
    const duplicate = members.some(other => other !== member && other.displayName === member.displayName);
    const role = member.role === 'LEADER' ? '팀장' : '멤버';
    const label = member.positionLabel || (duplicate ? role : '');
    return member.displayName + (label ? ' · ' + label : '');
  });
  const occurrences = new Map<string, number>();
  return { ...detail, members: members.map((member, i) => {
    const label = labels[i];
    if (labels.indexOf(label) === labels.lastIndexOf(label)) return { ...member, displayName: label };
    const n = (occurrences.get(label) ?? 0) + 1;
    occurrences.set(label, n);
    return { ...member, displayName: label + ' ' + n };
  }) };
}

export async function createTeam(accountId: string, name: string, key: string, signal: AbortSignal): Promise<Team> {
  return (await write('/api/teams', accountId, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ name }),
  })).json();
}

export async function changePosition(accountId: string, teamId: string, memberId: string, positionLabel: string | null, signal: AbortSignal) {
  await write(teamApiPath(teamId) + '/members/' + encodeURIComponent(memberId), accountId, signal, {
    method: 'PATCH', body: JSON.stringify({ positionLabel }),
  });
}

export async function changeTeamName(accountId: string, teamId: string, name: string, signal: AbortSignal): Promise<Team> {
  return (await write(teamApiPath(teamId), accountId, signal, {
    method: 'PATCH', body: JSON.stringify({ name }),
  })).json();
}

export async function transferTeamLeader(accountId: string, teamId: string, membershipId: string,
    key: string, signal: AbortSignal): Promise<TeamDetail> {
  return withMemberLabels(await (await write(teamApiPath(teamId) + '/leadership/transfer', accountId, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ membershipId }),
  })).json());
}

export async function issueInvite(accountId: string, teamId: string, replacing: string | null, signal: AbortSignal): Promise<IssuedInvite> {
  return (await write(teamApiPath(teamId) + '/invitations', accountId, signal,
    { method: 'POST', body: JSON.stringify({ replacing }) })).json();
}

export async function inviteFriend(accountId: string, teamId: string, friendshipId: string,
    replacing: string | null, key: string, signal: AbortSignal) {
  await write(teamApiPath(teamId) + '/friend-invitations', accountId, signal, {
    method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ friendshipId, replacing }),
  });
}

export async function acceptFriendInvite(accountId: string, id: string, signal: AbortSignal): Promise<Team> {
  return (await write('/api/invitations/' + encodeURIComponent(id) + '/accept', accountId, signal, {
    method: 'POST',
  })).json();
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
