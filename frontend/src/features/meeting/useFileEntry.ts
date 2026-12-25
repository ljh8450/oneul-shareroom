import { useOpeningPanels } from '../today/openingPanels';
import { useContext, useMemo, useState } from 'react';
import { WorkspaceRefresh } from '../../shared/api/useTeamRequests';
import { fileEntry } from './attachmentEntry';
import { getAttachments } from './catalogApi';

// Every mounted page owns its reader. Scope changes detach both consumers.
export function useFileEntry(accountId: string, teamId?: string, meetingId?: string, membershipId?: string) {
  const { workspaceRevision } = useContext(WorkspaceRefresh);
  const panel = useOpeningPanels();
  const [revision, refresh] = useState(0);
  return useMemo(() => ({
    read: fileEntry(signal => {
      const read = () => getAttachments(meetingId ?? null, null, signal, accountId);
      return meetingId || teamId ? read() : panel('files', signal, read, undefined, accountId);
    }),
    // Upload, revocation and manual refresh also invalidate the AI source list.
    reload: () => refresh(value => value + 1),
  }), [accountId, teamId, meetingId, membershipId, workspaceRevision, revision, panel]);
}
