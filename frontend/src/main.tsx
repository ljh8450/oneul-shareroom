import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import { captureInvite, restoreTeamReturn } from './teamEntry';
import './styles.css';

restoreTeamReturn();
captureInvite();

const root = document.getElementById('root');
if (!root) {
  throw new Error('React root element is missing.');
}

createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
