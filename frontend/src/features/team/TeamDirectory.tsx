import { useState, type ReactNode } from 'react';
import { MobileIcon } from '../../MobileIcon';
import './directory.css';

const pageSize = 8;

// Both lists are already scoped to the current viewer. Search only the labels shown on the page.
export function TeamDirectory<T>({ label, items, name, children, memory, role }: {
  label: '팀' | '멤버'; items: T[]; name: (item: T) => string; children: (item: T) => ReactNode;
  memory?: { search: string; page: number; role?: string };
  role?: (item: T) => '팀장' | '멤버';
}) {
  const [{ search, page, role: selected }, setView] = useState(() => ({
    search: memory?.search ?? '', page: memory?.page ?? 0, role: memory?.role ?? '전체',
  }));
  const leaders = role ? items.filter(item => role(item) === '팀장').length : 0;
  const canFilter = items.length > pageSize && leaders > 0 && leaders < items.length;
  const filter = canFilter ? selected : '전체';
  function change(text: string, index = 0, role = filter) {
    const next = { search: text, page: index, role };
    setView(next);
    if (memory) Object.assign(memory, next);
  }
  const query = search.trim().toLowerCase();
  const matches = items.filter(item => (filter === '전체' || role?.(item) === filter) &&
    (!query || name(item).toLowerCase().includes(query)));
  const pages = Math.ceil(matches.length / pageSize);
  const current = Math.max(0, Math.min(page, pages - 1));
  const hint = label + ' 이름 검색';

  return <>
    {canFilter && <div className="directory-roles" role="group" aria-label="내 역할">
      {['전체', '팀장', '멤버'].map((value, index) => <button type="button" key={value} aria-pressed={filter === value}
        onClick={() => change(search, 0, value)}>{value}<span>{[items.length, leaders, items.length - leaders][index]}</span></button>)}
    </div>}
    {(items.length > pageSize || search) && <div className="directory-tools">
      <input type="search" aria-label={hint} placeholder={hint} value={search}
        onKeyDown={event => { if (event.key === 'Escape' && !event.nativeEvent.isComposing) change(''); }}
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
