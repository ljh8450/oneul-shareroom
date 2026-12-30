import { useCallback, useEffect, useState } from 'react';
import type { Friend } from './friendEntry';

const previewMs = 12_000;
type Contact = Pick<Friend, 'id' | 'displayName'>;

// Retain only accepted contacts' names within the original 12 seconds. Key the
// preview by viewer even during the render that replaces the previous account.
export function useRecentFriends(viewer: string | undefined) {
  const [recent, setRecent] = useState<{ viewer: string; contacts: Contact[]; expires: number }>();
  const remember = useCallback((items?: Friend[]) => {
    const contacts = items?.filter(p => p.status === 'FRIEND').map(({ id, displayName }) => ({ id, displayName }));
    setRecent(viewer && contacts?.length ? { viewer, contacts, expires: Date.now() + previewMs } : undefined);
  }, [viewer]);
  useEffect(() => {
    if (!recent) return;
    const clear = () => setRecent(undefined);
    if (viewer !== recent.viewer || document.hidden) { clear(); return; }
    const timer = window.setTimeout(clear, recent.expires - Date.now());
    document.addEventListener('visibilitychange', clear);
    return () => {
      window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', clear);
    };
  }, [viewer, recent]);
  return { recent: recent?.viewer === viewer ? recent : undefined, remember };
}
