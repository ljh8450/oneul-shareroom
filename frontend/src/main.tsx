import './features/meeting/live/androidScreen';
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import { captureInvite, restoreTeamReturn } from './teamEntry';
import { canRegisterWorker, registerPushWorker } from './pwa';
import { hadSession } from './features/account/useSession';
import { workspace, today } from './screens';
import './styles.css';

restoreTeamReturn();
captureInvite();
// Load page code during the first authentication round trip. The session hint
// is only a download hint and cannot grant access to any account.
if (location.pathname !== '/' || hadSession()) {
  void workspace.warm();
  if (location.pathname === '/' || location.pathname === '/today') void today.warm();
}
if (canRegisterWorker()) void registerPushWorker().catch(() => {});

const root = document.getElementById('root');
if (!root) {
  throw new Error('React root element is missing.');
}

createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
