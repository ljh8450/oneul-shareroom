export type Account = {
  id: string;
  displayName: string;
  today: string;
  timeZone: 'Asia/Seoul';
  operator?: boolean;
  master?: boolean;
  aiUsage?: boolean;
  incidentOperator?: boolean;
};

export const googleLoginPath = '/oauth2/authorization/google';

export function sessionRequest(path: string, signal: AbortSignal, options?: RequestInit) {
  return fetch(path, { credentials: 'same-origin', cache: 'no-store', ...options, signal });
}

export async function readAccount(signal: AbortSignal): Promise<Account | null> {
  const response = await sessionRequest('/api/me', signal);
  if (response.status === 401) return null;
  if (!response.ok) throw new Error('Could not check the session.');

  const account = await response.json();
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

export async function endSession(signal: AbortSignal, accountId: string, subscriptionId?: string): Promise<'signed-out' | 'expired'> {
  const token = await readCsrfToken(signal);
  if (!token) return 'expired';
  const current = await readAccount(signal);
  if (!current) return 'expired';
  if (current.id !== accountId) throw new Error('The account changed before logout.');
  const headers = new Headers({ 'X-CSRF-TOKEN': token });
  if (subscriptionId) headers.set('X-Push-Subscription-Id', subscriptionId);
  const response = await sessionRequest('/api/logout', signal, {
    method: 'POST',
    headers,
  });
  if (response.status === 401) return 'expired';
  if (response.status !== 204) throw new Error('Could not end the session.');
  return 'signed-out';
}
