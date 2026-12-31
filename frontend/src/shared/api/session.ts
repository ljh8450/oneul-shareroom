export type Account = {
  id: string;
  displayName: string;
  guidePending?: boolean;
  today: string;
  timeZone: 'Asia/Seoul';
  operator?: boolean;
  master?: boolean;
  aiUsage?: boolean;
  incidentOperator?: boolean;
};

// Also works on mobile browsers without AbortSignal.any. Always detach the
// parent listener, including after successful requests in a long-running call.
export async function withTimeout<T>(parent: AbortSignal, ms: number, run: (signal: AbortSignal) => Promise<T>) {
  if (parent.aborted) throw new DOMException('Cancelled', 'AbortError');
  const child = new AbortController();
  const cancel = () => child.abort();
  parent.addEventListener('abort', cancel, { once:true });
  const timer = window.setTimeout(cancel, ms);
  try { return await run(child.signal); }
  finally {
    window.clearTimeout(timer);
    parent.removeEventListener('abort', cancel);
  }
}

export function sessionRequest(path: string, signal: AbortSignal, options?: RequestInit) {
  return fetch(path, { credentials: 'same-origin', cache: 'no-store', ...options, signal });
}

// Only in this document, never localStorage, IndexedDB or service worker storage.
let binding: { viewer: string; token: string; until: number } | undefined;
let generation = 0;
export function clearWriteToken() {
  binding = undefined;
  generation++;
}

declare global {
  interface Window {
    claimGuestHome?: () => boolean;
    takeOpeningSession?: (header: string, signal: AbortSignal) => Promise<Response> | undefined;
  }
}

export async function readAccount(signal: AbortSignal,
    receiveDay?: (account: Account, day: unknown, panels: boolean) => void,
    receiveTeams?: (account: Account, teams: unknown) => void): Promise<Account | null> {
  const header = receiveDay ? 'X-Include-Today' : receiveTeams ? 'X-Include-Teams' : undefined;
  const opening = header && window.takeOpeningSession?.(header, signal);
  const response = await (opening ?? sessionRequest('/api/me', signal,
    header ? { headers: { [header]: '1' } } : undefined));
  if (response.status === 401) { clearWriteToken(); return null; }
  // An unavailable page must not lock the user out of the rest of the workspace.
  // Retry only the smaller session check, never a denial, invalid response or cancellation.
  if ((receiveDay || receiveTeams) && response.status >= 500 && !signal.aborted) return readAccount(signal);
  if (!response.ok) throw new Error('Could not check the session.');

  const result = await response.json();
  signal.throwIfAborted();
  // The previous server ignores the opt-in header and returns a plain account.
  const combined = (receiveDay || receiveTeams) && result && typeof result === 'object'
    && ('account' in result || 'viewer' in result || 'day' in result || 'items' in result);
  const account = parseAccount(combined ? result.account : result);
  if (binding && account.id !== binding.viewer) clearWriteToken();
  if (combined) {
    if (!account.id || result.viewer !== account.id) throw new Error('Incorrect account in page entry.');
    if (receiveDay) receiveDay(account, result.day, response.headers.get('X-Today-Panels') === '1');
    else receiveTeams?.(account, result.items);
  }
  return account;
}

export function parseAccount(account: Account): Account {
  if (!account || typeof account.id !== 'string' || typeof account.displayName !== 'string'
    || account.timeZone !== 'Asia/Seoul' || typeof account.today !== 'string'
    || !/^\d{4}-\d{2}-\d{2}$/.test(account.today)
    || Number.isNaN(Date.parse(account.today))) {
    throw new Error('Invalid account response.');
  }

  return account;
}

async function readBinding(signal: AbortSignal): Promise<{token: string; viewer?: string} | null> {
  const csrf = await sessionRequest('/api/csrf', signal);
  if (csrf.status === 401) return null;
  if (!csrf.ok) throw new Error('Could not get a CSRF token.');

  const token = await csrf.json();
  if (token?.headerName !== 'X-CSRF-TOKEN' || typeof token.token !== 'string' || !token.token) {
    throw new Error('Invalid CSRF response.');
  }
  return token;
}

export async function readCsrfToken(signal: AbortSignal): Promise<string | null> {
  return (await readBinding(signal))?.token ?? null;
}

export async function writeToken(accountId: string, signal: AbortSignal) {
  if (binding && binding.viewer === accountId && performance.now() < binding.until) return binding.token;
  if (binding) clearWriteToken();
  const before = generation;
  const result = await readBinding(signal);
  if (!result || signal.aborted || before !== generation) return null;
  // Older server builds do not echo the authenticated viewer. Retain both checks there.
  if (result.viewer === undefined) return (await readAccount(signal))?.id === accountId ? result.token : null;
  if (result.viewer !== accountId) return null;
  binding = { viewer: accountId, token: result.token, until: performance.now() + 15 * 60_000 };
  return binding.token;
}
