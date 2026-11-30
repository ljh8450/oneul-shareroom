import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import './styles.css';

const root = document.getElementById('root');
if (!root) {
  throw new Error('React root element is missing.');
}

createRoot(root).render(
  <StrictMode>
    <main className="welcome">
      <h1>오늘, 공유함</h1>
      <p>웹 앱이 실행 중입니다.</p>
    </main>
  </StrictMode>,
);
