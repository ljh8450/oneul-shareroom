import { parseAccount, sessionRequest, withTimeout } from '../../shared/api/session';
import type { Account } from '../../shared/api/session';

export type Friend = {
  id: string; displayName: string; note: string | null; status: 'FRIEND' | 'RECEIVED' | 'SENT';
  unreadMessages?: number; unreadThrough?: string | null;
};
export type FriendList = { viewer: string; items: Friend[] };
type Entry = { account: Account; friends: FriendList };

// Only a missing route (e.g. a rolling deployment) can fall back to the two
// original requests. Never trust a partial response or retry a denial as success.
export async function readFriendEntry(signal: AbortSignal): Promise<Entry | null | undefined> {
  const response = await sessionRequest('/api/friends/entry', signal);
  if (response.status === 404) return undefined;
  if (response.status === 401) return null;
  if (!response.ok) throw new Error('Could not check the friend session.');
  const data = await response.json();
  const account = parseAccount(data?.account);
  const { viewer, items } = data;
  if (!viewer || viewer !== account.id || !Array.isArray(items) || !items.every((p: Friend) =>
    typeof p?.id === 'string' && !!p.id && typeof p.displayName === 'string'
    && (p.note === null || typeof p.note === 'string') && ['FRIEND', 'RECEIVED', 'SENT'].includes(p.status))) {
    throw new Error('Invalid friend entry.');
  }
  return { account, friends: { viewer, items } };
}

// Start only on a press of the Friends link. An abandoned gesture must
// never publish a result, update the session or seed the next navigation.
export function startFriendPress(link: HTMLAnchorElement) {
  const controller = new AbortController();
  const expires = performance.now() + 700;
  const result = withTimeout(controller.signal, 20000, readFriendEntry);
  // A rejected request may not have a consumer until pointerup (or ever).
  void result.catch(() => {});
  const press = { controller, expires, result, clicked: false };
  // The mouse may be released outside the link without a pointercancel.
  // Never claim that press for Enter, history navigation or another link.
  link.addEventListener('click', e => {
    press.clicked = e.detail > 0 && !e.defaultPrevented && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey;
  }, { once: true, signal: controller.signal });
  return press;
}
