import { useRef } from 'react';
import { useTeamAction } from '../../shared/api/useTeamRequests';

export function useSupportAction(checkSession: () => void) {
  const action = useTeamAction(checkSession);
  const pending = useRef<{ signature: string; key: string } | null>(null);

  function submit(input: unknown, perform: (key: string, signal: AbortSignal) => Promise<void>) {
    return action.run(async signal => {
      const signature = JSON.stringify(input);
      if (pending.current?.signature !== signature) pending.current = { signature, key: crypto.randomUUID() };
      await perform(pending.current.key, signal);
      if (!signal.aborted) pending.current = null;
    });
  }

  return { ...action, submit };
}
