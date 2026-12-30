import { useState, type ReactNode } from 'react';
import { MobileIcon } from '../../MobileIcon';
import './directory.css';

const pageSize = 8;

// Both lists are already scoped to the current viewer. Search only the labels shown on the page.
export function TeamDirectory<T>({ label, items, name, children, memory }: {
  label: '팀' | '멤버'; items: T[]; name: (item: T) => string; children: (item: T) => ReactNode;
  memory?: { search: string; page: number };
}) {
  const [{ search, page }, setView] = useState(() => ({ search: memory?.search ?? '', page: memory?.page ?? 0 }));
  function change(text: string, index = 0) {
    const next = { search: text, page: index };
    setView(next);
    if (memory) Object.assign(memory, next);
  }
  const query = search.trim().toLowerCase();
  const matches = query ? items.filter(item => name(item).toLowerCase().includes(query)) : items;
  const pages = Math.ceil(matches.length / pageSize);
  const current = Math.max(0, Math.min(page, pages - 1));
  const hint = label + ' 이름 검색';

  return <>
    {(items.length > pageSize || search) && <div className="directory-tools">
      <input type="search" aria-label={hint} placeholder={hint} value={search}
        onChange={event => change(event.target.value)} />
      {pages > 1 && <button type="button" aria-label={'이전 ' + label + ' 페이지'} disabled={!current}
        onClick={() => change(search, current - 1)}><MobileIcon name="right" /></button>}
      <span role="status">{pages > 1 ? (current + 1) + ' / ' + pages : matches.length + '건'}</span>
      {pages > 1 && <button type="button" aria-label={'다음 ' + label + ' 페이지'} disabled={current + 1 >= pages}
        onClick={() => change(search, current + 1)}><MobileIcon name="right" /></button>}
    </div>}
    {matches.length ? <ul className="team-rows directory-rows">
      {matches.slice(current * pageSize, (current + 1) * pageSize).map(item => children(item))}
    </ul> : query && <p>일치하는 {label === '팀' ? '팀이' : '멤버가'} 없어요.{' '}
      <button className="team-text-button" type="button" onClick={() => change('')}>검색 지우기</button>
    </p>}
  </>;
}
