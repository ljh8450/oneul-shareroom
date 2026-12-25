import { lazy, Suspense, useState } from 'react';
import './rich.css';

// Preserve the message and any unsent draft when a stale tab cannot fetch the formatter.
const Formatted = lazy(() => import('./Formatted').catch(() => ({
  default: ({ text }: { text: string }) => <>
    <p>{text}</p><small>서식을 불러오지 못해 원문을 표시해요. 새로고침한 뒤 다시 확인해 주세요.</small>
  </>,
})));

export function RichText({ text }: { text: string }) {
  const [plain, toggle] = useState(false);
  const formatted = /[*_~`#<>|\[\]\\]|^\s*(?:[-+]|\d+[.)])\s|https?:|^ {4}/m.test(text);
  return <div className="formatted-text">
    {!formatted || plain ? <p>{text}</p>
      : <Suspense fallback={<p>{text}</p>}><Formatted text={text} /></Suspense>}
    {formatted && <button type="button" className="team-text-button" onClick={() => toggle(!plain)}>
      {plain ? '서식 보기' : '원문 보기'}</button>}
  </div>;
}
