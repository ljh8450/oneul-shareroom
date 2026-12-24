import type { CatalogPage } from '../../shared/api/useCatalog';

const delays = [2400, 4800, 9600, 12000];

// One instance per room and viewer. The supplied fetcher checks the viewer on every response.
// The room write lock serializes sequence allocation, including friend invitations.
export function roomHistory<T extends { sequence: number; invitationStatus?: string | null }>(
  fetchPage: (query: string, signal: AbortSignal) => Promise<CatalogPage<T>>,
  now = () => performance.now(),
  pageSize = 30,
) {
  let history: CatalogPage<T> | undefined;
  let extended = false;
  let lastFull = 0;
  let live = false;
  let lastActivity = 0;
  let quiet = 0;

  function pendingInvite() {
    return history?.items.some(item => item.invitationStatus === 'PENDING');
  }

  function delay() {
    if (live && !pendingInvite()) return 300_000;
    return quiet && now() - lastActivity >= 60_000 && !pendingInvite() ? 24_000 : delays[quiet];
  }

  function reset() {
    history = undefined;
    quiet = 0;
  }

  function setLive(value: boolean) {
    live = value;
  }

  function windowed(items: T[], nextCursor: string | null) {
    return !extended && items.length > pageSize
      ? { items: items.slice(0, pageSize), nextCursor: String(items[pageSize - 1].sequence) }
      : { items, nextCursor };
  }

  // Sequences are global to the table. Only the previous sequence *in this room* identifies
  // a gap. Never advance the HTTP cursor over an unseen message, even during reconnect.
  function push(item: T, previous: number) {
    if (!history) return null;
    const head = history.items[0]?.sequence ?? 0;
    if (item.sequence <= head) return history;
    if (previous !== head) return null;
    history = windowed([item, ...history.items], history.nextCursor);
    quiet = 0;
    lastActivity = now();
    return history;
  }

  function has(test: (item: T) => boolean) {
    return history?.items.some(test);
  }

  async function read(cursor: string | null, signal: AbortSignal): Promise<CatalogPage<T>> {
    const prior = history;
    const head = prior?.items[0]?.sequence;
    // Names, account anonymization and invitations can change without adding a message.
    const after = !cursor && head && Number.isSafeInteger(head) && now() - lastFull < (live ? 900_000 : 60_000)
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
      const end = history?.items.findIndex(item => String(item.sequence) === cursor) ?? -1;
      history = history && end >= 0
        ? { items: [...history.items.slice(0, end + 1), ...page.items], nextCursor: page.nextCursor }
        : undefined;
      return page;
    }

    if (prior && after && !page.nextCursor && page.items.every(item => item.sequence > after)) {
      const items = [...page.items, ...prior.items];
      // Keep the same 30-message window until the user explicitly requests earlier pages.
      page = windowed(items, prior.nextCursor);
    } else {
      // Full page, a burst larger than one page, or an older server ignoring 'after'.
      // Never splice a partial burst across a gap. useCatalog follows the older cursor as needed.
      lastFull = now();
    }
    // A frame can land before React publishes the checking state. Keep only the verified
    // live suffix beyond both the request's initial head and the HTTP snapshot.
    if (prior && history && history !== prior) {
      const boundary = Math.max(head ?? 0, page.items[0]?.sequence ?? 0);
      const newer = history.items.filter(item => item.sequence > boundary);
      if (newer.length) page = windowed([...newer, ...page.items], page.nextCursor);
    }
    quiet = prior && head === page.items[0]?.sequence ? Math.min(delays.length - 1, quiet + 1) : 0;
    if (!quiet) lastActivity = now();
    history = page;
    return page;
  }

  return { read, reset, delay, setLive, push, has };
}
