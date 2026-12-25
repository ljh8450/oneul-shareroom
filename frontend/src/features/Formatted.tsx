import Markdown from 'react-markdown';
import gfm from 'remark-gfm';

export default function Formatted({ text }: { text: string }) {
  return <Markdown remarkPlugins={[gfm]} components={{
    img: ({ alt }) => <span>{alt || '외부 이미지'}</span>,
    a: ({ href, children }) => href && /^https?:\/\//i.test(href)
      ? <a href={href} target="_blank" rel="noopener noreferrer">{children}</a> : <span>{children}</span>,
    table: ({ children }) => <div className="table-scroll"><table>{children}</table></div>,
  }}>{text}</Markdown>;
}
