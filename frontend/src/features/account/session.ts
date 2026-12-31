import { clearWriteToken, readAccount, readCsrfToken, sessionRequest } from '../../shared/api/session.ts';

export const googleLoginPath = '/oauth2/authorization/google';

export async function endSession(signal: AbortSignal, accountId: string, subscriptionId?: string): Promise<'signed-out' | 'expired'> {
  clearWriteToken();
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
