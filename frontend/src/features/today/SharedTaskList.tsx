import { useState } from 'react';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import type { SharedTask } from './taskShareApi';
import { useTeamAction } from '../../shared/api/useTeamRequests';

export function SharedTaskList({ items, membershipId, enabled, checkSession, onRevoke }: {
  items: SharedTask[]; membershipId: string | undefined; enabled: boolean; checkSession: () => void;
  onRevoke: (id: string, signal: AbortSignal) => Promise<void>;
}) {
  const [selected, setSelected] = useState<string | null>(null);
  const action = useTeamAction(checkSession);
  const share = items.find(item => item.id === selected && item.sharedByMembershipId === membershipId);
  return <section className="team-card" aria-labelledby="shared-tasks-heading">
    <h2 id="shared-tasks-heading">공유된 할 일</h2>
    {items.length ? <ul className="team-rows">
      {items.map(item => <li key={item.id} className="planner-routine-row">
        <strong>{item.title}</strong>
        {item.dueAt && <p>기한 <SeoulDate value={item.dueAt} /></p>}
        {membershipId === item.sharedByMembershipId && <div className="team-actions">
          <button className="team-text-button team-danger-text" type="button" disabled={!enabled || action.busy}
            aria-label={item.title + ' 공유 철회'} onClick={() => { action.setError(null); setSelected(item.id); }}>공유 철회</button>
        </div>}
      </li>)}
    </ul> : <p>공유된 할 일이 없어요.</p>}
    {enabled && share && <ConfirmationDialog title="할 일 공유를 철회할까요?"
      description={`‘${share.title}’의 공개본이 회차에서 빠져요. 내 할 일은 계속 이용할 수 있어요.`}
      button="공유 철회 확정" busy={action.busy} error={action.error} close={() => setSelected(null)} confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          await onRevoke(share.id, signal);
          if (!signal.aborted) setSelected(null);
        });
      }} />}
  </section>;
}
