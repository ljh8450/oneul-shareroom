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

export async function readAccount(signal: AbortSignal): Promise<Account | null> {
  const response = await sessionRequest('/api/me', signal);
  if (response.status === 401) return null;
  if (!response.ok) throw new Error('Could not check the session.');

  return parseAccount(await response.json());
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

export async function readCsrfToken(signal: AbortSignal): Promise<string | null> {
  const csrf = await sessionRequest('/api/csrf', signal);
  if (csrf.status === 401) return null;
  if (!csrf.ok) throw new Error('Could not get a CSRF token.');

  const token = await csrf.json();
  if (token?.headerName !== 'X-CSRF-TOKEN' || typeof token.token !== 'string' || !token.token) {
    throw new Error('Invalid CSRF response.');
  }
  return token.token;
}
