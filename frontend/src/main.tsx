import './features/meeting/live/androidScreen';
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import { captureInvite, restoreTeamReturn } from './teamEntry';
import { canRegisterWorker, registerPushWorker } from './pwa';
import './styles.css';
import './mobile.css';
import './features/chat/chat.css';

restoreTeamReturn();
captureInvite();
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
