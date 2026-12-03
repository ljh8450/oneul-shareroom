import { useSyncExternalStore } from 'react';

type InstallPrompt = Event & {
  prompt(): Promise<{ outcome: 'accepted' | 'dismissed' }>;
};

let prompt: InstallPrompt | null = null;
let installed = window.matchMedia('(display-mode: standalone)').matches
  || (navigator as Navigator & { standalone?: boolean }).standalone === true;
const listeners = new Set<() => void>();
let worker: Promise<ServiceWorkerRegistration> | undefined;

window.addEventListener('beforeinstallprompt', event => {
  event.preventDefault();
  prompt = event as InstallPrompt;
  for (const listener of listeners) listener();
});
window.addEventListener('appinstalled', () => {
  installed = true;
  prompt = null;
  for (const listener of listeners) listener();
});

function subscribeToInstall(listener: () => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

function installState() {
  return installed ? 'installed' : prompt ? 'available' : 'manual';
}

export function useInstallState() {
  return useSyncExternalStore(subscribeToInstall, installState);
}

export async function installApp() {
  if (!prompt) return;
  const request = prompt;
  prompt = null;
  for (const listener of listeners) listener();
  const result = await request.prompt();
  if (result.outcome === 'accepted') installed = true;
  for (const listener of listeners) listener();
}

export function canRegisterWorker() {
  return window.isSecureContext && 'serviceWorker' in navigator;
}

export function registerPushWorker() {
  worker ??= navigator.serviceWorker.register('/push-worker.js', { updateViaCache: 'none' }).catch((error: unknown) => {
    worker = undefined;
    throw error;
  });
  return worker;
}

export async function activePushWorker() {
  const registration = await registerPushWorker();
  if (registration.active) return registration;
  let timeout = 0;
  try {
    return await Promise.race([
      navigator.serviceWorker.ready,
      new Promise<never>((_, reject) => {
        timeout = window.setTimeout(() => reject(new Error('Service worker is not ready.')), 8_000);
      }),
    ]);
  } finally {
    window.clearTimeout(timeout);
  }
}
