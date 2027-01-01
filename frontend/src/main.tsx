import './features/meeting/live/androidScreen';
import { StrictMode } from 'react';
import { createRoot, hydrateRoot } from 'react-dom/client';
import { App } from './App';
import { captureInvite, plannerPath, restoreTeamReturn } from './teamEntry';
import { canRegisterWorker, registerPushWorker } from './pwa';
import { hadSession } from './features/account/useSession';
import { workspace, today, dashboard } from './screens';

restoreTeamReturn();
captureInvite();
// Load page code during the first authentication round trip. The session hint
// is only a download hint and cannot grant access to any account.
if (location.pathname !== '/' || hadSession() ||
    (performance.getEntriesByType('navigation')[0] as PerformanceNavigationTiming | undefined)
      ?.serverTiming?.some(metric => metric.name === 'app')) {
  void workspace.warm();
  if (location.pathname === '/' || location.pathname === '/today' || location.pathname === plannerPath) void today.warm();
  if (location.pathname === plannerPath) void dashboard.warm();
}
if (canRegisterWorker()) void registerPushWorker().catch(() => {});

const root = document.getElementById('root');
if (!root) {
  throw new Error('React root element is missing.');
}

// Claim the document before scheduling a render. A later 401 must never
// replace React's tree or a focused link.
const initialGuest = window.claimGuestHome?.() ?? false;
const app = <StrictMode><App initialGuest={initialGuest} /></StrictMode>;
if (initialGuest) hydrateRoot(root, app);
else createRoot(root).render(app);
