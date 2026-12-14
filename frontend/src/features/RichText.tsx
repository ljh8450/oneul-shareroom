import { useState } from 'react';
import Markdown from 'react-markdown';
import gfm from 'remark-gfm';
import './rich.css';

export function RichText({ text }: { text: string }) {
  const [plain, toggle] = useState(false);
  const formatted = /[*_~`#<>|\[\]\\]|^\s*(?:[-+]|\d+[.)])\s|https?:|^ {4}/m.test(text);
  return <div className="formatted-text">
    {!formatted || plain ? <p>{text}</p> : <Markdown remarkPlugins={[gfm]} components={{
      img: ({ alt }) => <span>{alt || '외부 이미지'}</span>,
      a: ({ href, children }) => href && /^https?:\/\//i.test(href)
        ? <a href={href} target="_blank" rel="noopener noreferrer">{children}</a> : <span>{children}</span>,
      table: ({ children }) => <div className="table-scroll"><table>{children}</table></div>,
    }}>{text}</Markdown>}
    {formatted && <button type="button" className="team-text-button" onClick={() => toggle(!plain)}>
      {plain ? '서식 보기' : '원문 보기'}</button>}
  </div>;
}
