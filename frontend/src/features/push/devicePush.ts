import { createContext, useCallback, useEffect, useState } from 'react';
import { activePushWorker, canRegisterWorker } from '../../pwa';
import { readTeamJson, TeamApiError, write } from '../../shared/api/http';
import { readAccount, sessionRequest } from '../../shared/api/session';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

const receiptKey = 'shareroom:push-device';
const pendingKey = 'shareroom:push-permission-request';
const enrollmentKey = 'shareroom:push-enrollment';
const onboardingKey = 'shareroom:push-onboarding:';
// A browser grant is shared by accounts. Resume only the account's own request.
function pendingAccount() {
  try { return localStorage.getItem(pendingKey); } catch { return null; }
}

// A failed POST may already have reached the server. Keep only its account, login epoch and
// endpoint digest so a retry can reuse the fresh subscription without reviving an orphan.
let memoryEnrollment: string | undefined;
function enrollment() {
  if (memoryEnrollment !== undefined) return memoryEnrollment;
  try { return localStorage.getItem(enrollmentKey) ?? ''; } catch { return ''; }
}

function rememberEnrollment(value: string) {
  try {
    if (value) localStorage.setItem(enrollmentKey, value);
    else localStorage.removeItem(enrollmentKey);
    memoryEnrollment = undefined;
  } catch { memoryEnrollment = value; }
}

function clearPendingPush(accountId: string) {
  if (enrollment().startsWith(accountId + ':')) rememberEnrollment('');
  try { if (pendingAccount() === accountId) localStorage.removeItem(pendingKey); } catch { /* Storage unavailable. */ }
}

// Only an explicit enable reverses "off". Completing a late request must never overwrite it.
const memoryChoice = new Map<string, string>();
function setChoice(accountId: string, value: '1' | 'off') {
  memoryChoice.set(accountId, value);
  try { localStorage.setItem(onboardingKey + accountId, value); } catch { /* Use the in-tab choice. */ }
}

function choice(accountId: string) {
  try { return localStorage.getItem(onboardingKey + accountId) ?? memoryChoice.get(accountId); }
  catch { return memoryChoice.get(accountId); }
}
const logoutEpochKey = 'shareroom:push-logout:';
const memoryEpoch = new Map<string, string>();
function sessionEpoch(accountId: string) {
  try { return localStorage.getItem(logoutEpochKey + accountId) ?? memoryEpoch.get(accountId) ?? ''; }
  catch { return memoryEpoch.get(accountId) ?? ''; }
}

function nativeAndroid() {
  try {
    if (new URLSearchParams(location.search).get('source') === 'android'
      || document.referrer.startsWith('android-app://com.oneul.shareroom.mobile/')) sessionStorage.setItem('shareroom:android', '1');
    return sessionStorage.getItem('shareroom:android') === '1';
  } catch { return false; }
}
const android = nativeAndroid();
export { android as androidApp };
export const appleMobile = /iPhone|iPad|iPod/.test(navigator.userAgent)
  || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
export const appleNeedsInstall = appleMobile && !window.matchMedia('(display-mode: standalone)').matches
  && (navigator as Navigator & { standalone?: boolean }).standalone !== true;
const subscriptions = '/api/push/subscriptions';
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;
type DeviceReceipt = { accountId: string; id: string; digest: string; epoch?: string; native?: boolean };
export type DeviceKind = 'checking' | 'unsupported' | 'denied' | 'off' | 'registered' | 'unavailable';
export const DeviceState = createContext<DeviceKind>('checking');
let memoryReceipt: DeviceReceipt | null = null;
let memoryOnly = false;

function storedReceipt(): DeviceReceipt | null {
  if (memoryOnly) return memoryReceipt;
  try {
    const data = JSON.parse(localStorage.getItem(receiptKey) ?? 'null');
    return data && typeof data.accountId === 'string' && uuid.test(data.accountId)
      && typeof data.id === 'string' && uuid.test(data.id)
      && typeof data.digest === 'string' && /^[a-f0-9]{64}$/.test(data.digest) ? data : null;
  } catch {
    return memoryReceipt;
  }
}

function storeReceipt(receipt: DeviceReceipt | null) {
  memoryReceipt = receipt;
  try {
    if (receipt) localStorage.setItem(receiptKey, JSON.stringify(receipt));
    else localStorage.removeItem(receiptKey);
    memoryOnly = false;
  } catch {
    memoryOnly = true;
  }
}

export function receiptFor(accountId: string | undefined) {
  const receipt = storedReceipt();
  return receipt?.accountId === accountId ? receipt : null;
}

function sameReceipt(receipt: DeviceReceipt) {
  const current = storedReceipt();
  return current?.id === receipt.id && current.accountId === receipt.accountId && current.digest === receipt.digest;
}

function canPush() {
  return !appleNeedsInstall && canRegisterWorker() && 'PushManager' in window
    && typeof window.Notification?.requestPermission === 'function';
}

function withDeviceLock<T>(work: () => Promise<T>) {
  return navigator.locks ? navigator.locks.request(receiptKey, work) : work();
}

async function digest(endpoint: string) {
  const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(endpoint));
  return Array.from(new Uint8Array(bytes), byte => byte.toString(16).padStart(2, '0')).join('');
}

async function unsubscribe(manager: PushManager, subscription: PushSubscription) {
  if (!await subscription.unsubscribe() && (await manager.getSubscription())?.endpoint === subscription.endpoint) {
    throw new Error('Could not disconnect the browser subscription.');
  }
}

async function unsubscribeReceipt(receipt: DeviceReceipt) {
  if (!sameReceipt(receipt)) return;
  if (canPush()) {
    const { pushManager } = await activePushWorker();
    const browser = await pushManager.getSubscription();
    if (browser && await digest(browser.endpoint) === receipt.digest && sameReceipt(receipt)) {
      await unsubscribe(pushManager, browser);
    }
  }
}

async function releaseReceipt(receipt: DeviceReceipt) {
  await unsubscribeReceipt(receipt);
  if (sameReceipt(receipt)) storeReceipt(null);
}

export async function clearDeviceAfterLogout(accountId: string) {
  const ended = sessionEpoch(accountId);
  const next = crypto.randomUUID();
  memoryEpoch.set(accountId, next);
  try { localStorage.setItem(logoutEpochKey + accountId, next); } catch { /* Use the in-tab epoch. */ }
  clearPendingPush(accountId);
  await withDeviceLock(async () => {
    const receipt = receiptFor(accountId);
    if (receipt && (receipt.epoch ?? '') === ended) await releaseReceipt(receipt);
  });
}

async function revokeReceipt(receipt: DeviceReceipt, signal: AbortSignal) {
  try {
    if (android) {
      try {
        await write('/api/push/native-devices/' + receipt.id, receipt.accountId, signal, { method: 'DELETE' });
        return;
      } catch (error) { if (!(error instanceof TeamApiError) || error.status !== 404) throw error; }
    }
    await write(subscriptions + '/' + receipt.id, receipt.accountId, signal, { method: 'DELETE' });
  } catch (error) {
    if (!(error instanceof TeamApiError) || error.status !== 404) throw error;
  }
}

async function subscriptionActive(receipt: DeviceReceipt, signal: AbortSignal) {
  const response = await sessionRequest(subscriptions + '/' + receipt.id, signal);
  if (response.status === 204) return true;
  if (response.status === 404) return false;
  throw new TeamApiError(response.status, '');
}

async function inspectDevice(accountId: string, signal: AbortSignal, releaseOther = true): Promise<DeviceKind> {
  if (!canPush()) return 'unsupported';
  const previous = storedReceipt();
  if (releaseOther && previous && previous.accountId !== accountId) {
    await withDeviceLock(async () => {
      // A different tab may already have signed in and registered the browser.
      if ((await readAccount(signal))?.id !== accountId) return;
      signal.throwIfAborted();
      await releaseReceipt(previous);
    }).catch(() => {});
  }
  if (Notification.permission === 'denied') return 'denied';
  const receipt = receiptFor(accountId);
  if (!receipt || Notification.permission !== 'granted') return 'off';

  const registration = await activePushWorker();
  const subscription = await registration.pushManager.getSubscription();
  if (!subscription || await digest(subscription.endpoint) !== receipt.digest) return 'off';
  return await subscriptionActive(receipt, signal) ? 'registered' : 'off';
}

async function pushKey(signal: AbortSignal) {
  const { publicKey } = await readTeamJson<{ publicKey: string }>('/api/push/config', signal);
  if (typeof publicKey !== 'string' || !/^[A-Za-z0-9_-]{87}$/.test(publicKey)) {
    throw new Error('Invalid Web Push public key.');
  }
  return Uint8Array.from(atob(publicKey.replaceAll('-', '+').replaceAll('_', '/') + '='), char => char.charCodeAt(0));
}

async function register(accountId: string, epoch: string, subscription: PushSubscription, signal: AbortSignal) {
  const { keys } = subscription.toJSON();
  if (!keys?.p256dh || !keys.auth) throw new Error('Incomplete browser subscription.');
  const fingerprint = await digest(subscription.endpoint);
  rememberEnrollment(accountId + ':' + epoch + ':' + fingerprint);
  const response = await write(subscriptions, accountId, signal, {
    method: 'POST', body: JSON.stringify({ endpoint: subscription.endpoint, keys: { p256dh: keys.p256dh, auth: keys.auth } }),
  });
  const { id } = await response.json();
  if (typeof id !== 'string' || !uuid.test(id)) throw new Error('Invalid Web Push subscription ID.');
  signal.throwIfAborted();
  const receipt = { accountId, id, digest: fingerprint, epoch };
  storeReceipt(receipt);
  if (android) {
    const registration = await write('/api/push/native-devices/' + id, accountId, signal, {
      method: 'PUT', body: JSON.stringify({ platform: 'ANDROID', deliveryToken: id }),
    });
    const device = await registration.json();
    if (device.id !== id || device.active !== true || device.platform !== 'ANDROID') {
      throw new Error('Invalid Android registration.');
    }
    signal.throwIfAborted();
    storeReceipt({ ...receipt, native: true });
  }
}

async function enableDevice(accountId: string, epoch: string, signal: AbortSignal) {
  const { pushManager } = await activePushWorker();
  const key = await pushKey(signal);
  if ((await readAccount(signal))?.id !== accountId) throw new TeamApiError(401, 'AUTH_REQUIRED');
  let subscription = await pushManager.getSubscription();
  const previousEndpoint = subscription?.endpoint;
  const previous = storedReceipt();
  const browserKey = subscription?.options.applicationServerKey;
  const fingerprint = subscription && await digest(subscription.endpoint);
  const endpointChanged = previous && subscription && fingerprint !== previous.digest;
  const orphan = !previous && subscription && enrollment() !== accountId + ':' + epoch + ':' + fingerprint;
  const keyChanged = browserKey && (browserKey.byteLength !== key.length
    || new Uint8Array(browserKey).some((byte, index) => byte !== key[index]));
  const serverRevoked = previous?.accountId === accountId && subscription && !endpointChanged
    && !await subscriptionActive(previous, signal);
  signal.throwIfAborted();
  if (previous?.accountId === accountId && (!subscription || endpointChanged || keyChanged)) {
    await revokeReceipt(previous, signal);
    if (sameReceipt(previous)) storeReceipt(null);
  }
  if (subscription && (orphan || serverRevoked || keyChanged || (previous && previous.accountId !== accountId && !endpointChanged))) {
    await unsubscribe(pushManager, subscription);
    subscription = null;
  }

  const subscribe = async (retired: string | undefined) => {
    signal.throwIfAborted();
    const fresh = await pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: key });
    if (fresh.endpoint === retired) throw new Error('The browser returned the retired subscription.');
    return fresh;
  };
  let current = subscription ?? await subscribe(previousEndpoint);
  try {
    try {
      await register(accountId, epoch, current, signal);
    } catch (error) {
      if (!(error instanceof TeamApiError) || error.status !== 409 || error.code !== 'PUSH_ENDPOINT_CONFLICT') throw error;
      signal.throwIfAborted();
      await unsubscribe(pushManager, current);
      current = await subscribe(current.endpoint);
      await register(accountId, epoch, current, signal);
    }
  } finally {
    // The server may have accepted a POST even if its acknowledgement was lost.
    if (choice(accountId) === 'off' || sessionEpoch(accountId) !== epoch) {
      if ((await pushManager.getSubscription())?.endpoint === current.endpoint) await unsubscribe(pushManager, current);
    }
  }
}

// Called with the device lock held. Keep the receipt on failure so cleanup can be retried.
async function finishOptOut(accountId: string, signal: AbortSignal): Promise<DeviceKind> {
  const receipt = receiptFor(accountId);
  if (receipt) {
    try { await unsubscribeReceipt(receipt); }
    finally { await revokeReceipt(receipt, signal); }
    if (sameReceipt(receipt)) storeReceipt(null);
  }
  return canPush() ? (Notification.permission === 'denied' ? 'denied' : 'off') : 'unsupported';
}

async function finishEnrollment(accountId: string, epoch: string, signal: AbortSignal): Promise<DeviceKind> {
  signal.throwIfAborted();
  if (sessionEpoch(accountId) !== epoch) return 'off';
  if (choice(accountId) === 'off') return finishOptOut(accountId, signal);
  // Once registration starts, finish recording its receipt even if a UI refresh aborts the read.
  const transaction = AbortSignal.timeout(60_000);
  try {
    await enableDevice(accountId, epoch, transaction);
  } finally {
    if (sessionEpoch(accountId) !== epoch) {
      const receipt = receiptFor(accountId);
      if (receipt?.epoch === epoch) await releaseReceipt(receipt);
    } else if (choice(accountId) === 'off') {
      await finishOptOut(accountId, AbortSignal.timeout(60_000));
    }
  }
  if (sessionEpoch(accountId) !== epoch || choice(accountId) === 'off') return 'off';
  clearPendingPush(accountId);
  return 'registered';
}

export function useDevicePush(accountId: string, active: boolean, checkSession: () => void) {
  const read = useCallback(async (signal: AbortSignal) => {
    const epoch = sessionEpoch(accountId);
    const other = pendingAccount();
    if (other && other !== accountId && (await readAccount(signal))?.id === accountId) clearPendingPush(other);
    if (choice(accountId) === 'off' && receiptFor(accountId)) {
      return withDeviceLock(() => choice(accountId) === 'off'
        ? finishOptOut(accountId, signal) : inspectDevice(accountId, signal, false));
    }
    const state = await inspectDevice(accountId, signal);
    if (!canPush() || Notification.permission !== 'granted') return state;
    const needsNative = () => android && !receiptFor(accountId)?.native;
    if (pendingAccount() !== accountId && !(state === 'registered' && needsNative())) return state;
    return withDeviceLock(async () => {
      signal.throwIfAborted();
      const current = await inspectDevice(accountId, signal, false);
      if (pendingAccount() !== accountId && !(current === 'registered' && needsNative())) return current;
      if (choice(accountId) === 'off') return finishOptOut(accountId, signal);
      if (current !== 'registered' || needsNative()) return finishEnrollment(accountId, epoch, signal);
      clearPendingPush(accountId);
      return current;
    });
  }, [accountId]);
  const [permissionRevision, setPermissionRevision] = useState(0);
  const { result, update, reload } = useTeamQuery(read, active, checkSession, true, permissionRevision);
  const action = useTeamAction(checkSession);
  const [dismissed, setDismissed] = useState(() => Boolean(choice(accountId)));
  useEffect(() => {
    if (!active || !canPush()) return;
    let mounted = true;
    let status: PermissionStatus | undefined;
    const changed = () => { if (mounted) setPermissionRevision(value => value + 1); };
    // The iOS Settings app may change a grant without a Permissions API event.
    const resume = () => {
      if (document.visibilityState === 'visible' && (appleMobile || pendingAccount() === accountId)) changed();
    };
    void navigator.permissions?.query({ name: 'notifications' }).then(result => {
      if (mounted) { status = result; status.addEventListener('change', changed); }
    }).catch(() => {});
    document.addEventListener('visibilitychange', resume);
    window.addEventListener('focus', resume);
    return () => {
      mounted = false;
      status?.removeEventListener('change', changed);
      document.removeEventListener('visibilitychange', resume);
      window.removeEventListener('focus', resume);
    };
  }, [active, accountId]);

  useEffect(() => {
    function recheck(event: StorageEvent) {
      if (event.key === receiptKey || event.key === onboardingKey + accountId) reload();
    }
    window.addEventListener('storage', recheck);
    return () => window.removeEventListener('storage', recheck);
  }, [reload, accountId]);

  function enable() {
    void action.run(async signal => {
      if (!canPush()) return;
      const epoch = sessionEpoch(accountId);
      setChoice(accountId, '1');
      try { localStorage.setItem(pendingKey, accountId); } catch { /* Direct grant still works. */ }
      // Start the browser permission prompt directly in the click or keyboard event.
      if (Notification.permission === 'default') await Notification.requestPermission();
      signal.throwIfAborted();
      if (Notification.permission !== 'granted') {
        if (Notification.permission === 'denied') clearPendingPush(accountId);
        update(() => Notification.permission === 'denied' ? 'denied' : 'off');
        return;
      }
      const state = await withDeviceLock(async () => {
        const current = await inspectDevice(accountId, signal, false);
        if (choice(accountId) === 'off') return finishOptOut(accountId, signal);
        if (sessionEpoch(accountId) !== epoch) return 'off' as const;
        if (current !== 'registered' || (android && !receiptFor(accountId)?.native)) return finishEnrollment(accountId, epoch, signal);
        clearPendingPush(accountId);
        return current;
      });
      if (!signal.aborted) update(() => state);
    });
  }

  function disable() {
    setChoice(accountId, 'off');
    clearPendingPush(accountId);
    setDismissed(true);
    void action.run(async signal => {
      const state = await withDeviceLock(() => choice(accountId) === 'off'
        ? finishOptOut(accountId, signal) : inspectDevice(accountId, signal, false));
      if (!signal.aborted) update(() => state);
    });
  }

  const state: DeviceKind = result.kind === 'loading' ? 'checking'
    : result.kind === 'error' || result.refreshFailure ? 'unavailable' : result.data;
  const installed = android || window.matchMedia('(display-mode: standalone)').matches
    || (navigator as Navigator & { standalone?: boolean }).standalone === true;
  return { state, busy: action.busy, error: action.error, canDisable: Boolean(receiptFor(accountId)),
    offer: installed && !dismissed && choice(accountId) !== 'off' && state === 'off', dismiss: disable, enable, disable, reload };
}
