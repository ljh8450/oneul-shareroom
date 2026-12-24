import type { CatalogPage } from '../../shared/api/useCatalog';

const pageSize = 30;
const delays = [2400, 4800, 9600, 12000];

// One instance per room and viewer. The supplied fetcher checks the viewer on every response.
// The room write lock serializes sequence allocation, including friend invitations.
export function roomHistory<T extends { sequence: number; invitationStatus?: string | null }>(
  fetchPage: (query: string, signal: AbortSignal) => Promise<CatalogPage<T>>,
  now = () => performance.now(),
) {
  let history: CatalogPage<T> | undefined;
  let extended = false;
  let reconcileAt = 0;
  let lastActivity = 0;
  let quiet = 0;

  function pendingInvite() {
    return history?.items.some(item => item.invitationStatus === 'PENDING');
  }

  function delay() {
    return quiet && now() - lastActivity >= 60_000 && !pendingInvite() ? 24_000 : delays[quiet];
  }

  function reset() {
    history = undefined;
    quiet = 0;
  }

  async function read(cursor: string | null, signal: AbortSignal): Promise<CatalogPage<T>> {
    const prior = history;
    const head = prior?.items[0]?.sequence;
    // Names, account anonymization and invitations can change without adding a message.
    const after = !cursor && head && Number.isSafeInteger(head) && now() < reconcileAt
      && !pendingInvite() ? head : undefined;
    const query = cursor ? '?cursor=' + encodeURIComponent(cursor) : after ? '?after=' + after : '';
    let page;
    try {
      page = await fetchPage(query, signal);
    } catch (error) {
      if (!signal.aborted) reset();
      throw error;
    }
    signal.throwIfAborted();

    if (cursor) {
      // useCatalog requests older pages when extending or restoring a previously loaded range.
      extended = true;
      const end = prior?.items.findIndex(item => String(item.sequence) === cursor) ?? -1;
      history = prior && end >= 0
        ? { items: [...prior.items.slice(0, end + 1), ...page.items], nextCursor: page.nextCursor }
        : undefined;
      return page;
    }

    if (prior && after && !page.nextCursor && page.items.every(item => item.sequence > after)) {
      const items = [...page.items, ...prior.items];
      // Keep the same 30-message window until the user explicitly requests earlier pages.
      page = !extended && items.length > pageSize
        ? { items: items.slice(0, pageSize), nextCursor: String(items[pageSize - 1].sequence) }
        : { items, nextCursor: prior.nextCursor };
    } else {
      // Full page, a burst larger than one page, or an older server ignoring 'after'.
      // Never splice a partial burst across a gap. useCatalog follows the older cursor as needed.
      reconcileAt = now() + 60_000;
    }
    quiet = prior && head === page.items[0]?.sequence ? Math.min(delays.length - 1, quiet + 1) : 0;
    if (!quiet) lastActivity = now();
    history = page;
    return page;
  }

  return { read, reset, delay };
}
