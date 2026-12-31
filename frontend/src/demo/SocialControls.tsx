import { useState } from 'react';
import { MobileIcon } from '../MobileIcon';
import { Sheet } from './Sheets';
import { modes, pageSize, type Mode, type Social, type SocialPage } from './social';

export type Search = { query: string; page: number };
export const blank: Search = { query: '', page: 0 };
export type View = {
  team: string; teamSearch: Search; tab: '회차' | '지난 회차' | '멤버' | '초대';
  friends: Search; unread: boolean; requests: boolean; chat: string;
  inbox: { filter: string; kind: string; page: number };
};
export const initial: View = {
  team: '', teamSearch: blank, tab: '회차', friends: blank, unread: false, requests: false, chat: '',
  inbox: { filter: '전체', kind: '모든 종류', page: 0 },
};
export type Controls = {
  data: Social;
  view: View;
  save: (next: Social, feedback?: string) => void;
  show: (changes: Partial<View>, page?: SocialPage) => void;
};

export function ExamplesBar({ mode, change, reset, planner }: {
  mode: Mode; change: (mode: Mode) => void; reset: () => void; planner?: boolean;
}) {
  const [confirm, setConfirm] = useState(false);
  return <>
    <div className="examples">
      <strong>예시</strong>
      <div role="group" aria-label="예시 데이터">
        {modes.map(m => <button key={m} aria-pressed={m === mode} onClick={() => change(m)}>{m}</button>)}
      </div>
      <button className="icon" aria-label="현재 예시 초기화" title="현재 예시 초기화" onClick={() => setConfirm(true)}>
        <MobileIcon name="refresh" />
      </button>
    </div>
    {confirm && <Sheet close={() => setConfirm(false)} title="이 예시를 초기화할까요?">
      {planner ? <p>‘{mode}’ 일정과 회고를 처음으로 되돌려요. {mode === '보통' && '오늘의 계획, 팀에서 가져온 준비와 집중 기록 및 타이머도 초기화해요. '}다른 예시는 유지돼요.</p>
        : <p>‘{mode}’에서 바꾼 팀, 친구와 알림만 지워요. 내 계획과 다른 예시는 유지돼요.</p>}
      <div className="actions">
        <button className="secondary" onClick={() => setConfirm(false)}>취소</button>
        <button className="primary" onClick={() => { setConfirm(false); reset(); }}>초기화하기</button>
      </div>
    </Sheet>}
  </>;
}

export function Badge({ name, round = false }: { name: string; round?: boolean }) {
  return <span className={'initial' + (round ? ' round' : '')} aria-hidden="true">{[...name][0]}</span>;
}

export function Empty({ icon, title, children }: {
  icon: 'team' | 'addFriend' | 'inbox' | 'chat'; title: string; children: React.ReactNode;
}) {
  return <div className="demo-empty">
    <span><MobileIcon name={icon} /></span><h3>{title}</h3>{children}
  </div>;
}

export function Pager({ total, page, label, select }: {
  total: number; page: number; label: string; select: (page: number) => void;
}) {
  const pages = Math.ceil(total / pageSize);
  if (pages < 2) return null;
  return <div className="pager">
    <button className="icon back" disabled={!page} aria-label={'이전 ' + label + ' 페이지'} onClick={() => select(page - 1)}>
      <MobileIcon name="right" />
    </button>
    <span aria-live="polite">{page + 1} / {pages}</span>
    <button className="icon" disabled={page === pages - 1} aria-label={'다음 ' + label + ' 페이지'} onClick={() => select(page + 1)}>
      <MobileIcon name="right" />
    </button>
  </div>;
}

export function Directory<T>({ items, label, describe, children, extra, memory, hint, always = false }: {
  items: T[]; label: string; describe: (item: T) => string; children: (item: T) => React.ReactNode;
  extra?: React.ReactNode; memory?: { state: Search; change: (state: Search) => void }; hint?: string; always?: boolean;
}) {
  const [local, setLocal] = useState(blank);
  const { query, page } = memory?.state ?? local;
  const change = memory?.change ?? setLocal;
  const term = query.trim().toLowerCase();
  const matches = term ? items.filter(i => describe(i).toLowerCase().includes(term)) : items;
  const current = Math.max(0, Math.min(page, Math.ceil(matches.length / pageSize) - 1));
  const title = hint ?? label + ' 이름 검색';
  return <>
    {(always || query || items.length > pageSize) && <div className="directory-search">
      <input type="search" placeholder={title} aria-label={title} value={query}
        onChange={e => change({ query: e.target.value, page: 0 })} />
      {extra}
      <Pager total={matches.length} page={current} label={label} select={page => change({ query, page })} />
    </div>}
    {matches.length ? <div className="entries">{matches.slice(current * pageSize, (current + 1) * pageSize).map(children)}</div>
      : <div className="row"><p role="status">{term ? '검색 결과가 없어요.' : '표시할 항목이 없어요.'}</p>
        {query && <button className="subtle" onClick={() => change(blank)}>검색 지우기</button>}</div>}
  </>;
}

export function NameSheet({ title, label, hint, submit, close, save, children }: {
  title: string; label: string; hint: string; submit: string; close: () => void;
  save: (name: string) => string | void; children?: React.ReactNode;
}) {
  const [name, setName] = useState('');
  const [error, setError] = useState('');
  return <Sheet title={title} close={close}>
    <form onSubmit={e => {
      e.preventDefault();
      const value = name.trim();
      const message = value ? save(value) : '이름을 입력해 주세요.';
      if (message) setError(message);
      else close();
    }}>
      <label>{label}<input autoComplete="off" placeholder={hint} maxLength={40} value={name}
        onChange={e => { setName(e.target.value); setError(''); }} /></label>
      {children}
      {error && <div role="alert">{error}</div>}
      <div className="actions">
        <button type="button" className="secondary" onClick={close}>취소</button>
        <button className="primary">{submit}</button>
      </div>
    </form>
  </Sheet>;
}
