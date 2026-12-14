import { useEffect, useRef, useState } from 'react';
import type { Account } from '../../shared/api/session';
import { write } from '../../shared/api/http';
import { guideTopics } from './guideTopics';
import { PlannerIntro } from './PlannerIntro';
import './firstGuide.css';

const normal = (value: string) => value.toLowerCase().replace(/\s/g, '');

function GuideDialog({ account, initial, finish }: {
  account: Account; initial: string; finish: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [topic, setTopic] = useState(initial);
  const [query, setQuery] = useState('');
  const topics = guideTopics(account);
  const search = normal(query);
  const results = topics.map(group => ({
    ...group, items: group.items.filter(item => search
      ? normal([group.name, ...item].join(' ')).includes(search)
      : group.name === topic),
  })).filter(group => group.items.length);

  useEffect(() => {
    const element = dialog.current!;
    element.showModal();
    return () => element.close();
  }, []);

  return <dialog className="guide-dialog" ref={dialog} aria-label="기능별 이용 안내"
    onCancel={finish} onKeyDown={event => {
      if (event.key === 'Escape' && !event.nativeEvent.isComposing) {
        event.preventDefault();
        finish();
      }
    }}>
    <header>
      <h2>기능별 이용 안내</h2>
      <button type="button" className="team-secondary" onClick={finish}>닫기</button>
    </header>
    <div className="guide-scroll">
      <input type="search" aria-label="이용 방법 검색" placeholder="기능 검색 · 루틴, 초대, 응원…" value={query}
        onChange={event => setQuery(event.target.value)} />
      <select className="guide-select" aria-label="관심 주제" value={search ? '' : topic}
        onChange={event => { setQuery(''); setTopic(event.target.value); }}>
        <option disabled value="">다른 주제 고르기</option>
        {topics.map(({ name }) => <option key={name} value={name}>{name}</option>)}
      </select>
      <div className="guide-choices" role="group" aria-label="관심 주제">
        {topics.map(({ name }) => <button type="button" key={name} aria-pressed={!search && name === topic}
          onClick={() => { setQuery(''); setTopic(name); }}>{name}</button>)}
      </div>
      <p className="guide-hint" role="status">{search
        ? results.length ? '검색 결과 ' + results.reduce((n, group) => n + group.items.length, 0) + '개' : '결과가 없어요. 다른 단어나 위 주제를 골라 보세요.'
        : <><span className="guide-phone-tip">메뉴가 안 보이면 더보기를 열어 보세요.</span>
          <span className="guide-wide-tip">{topic} · 역할과 기기에 따라 보이는 메뉴가 달라요.</span></>}</p>
      {results.map(group => <section key={group.name}>
        <div className="guide-row">
          <h3>{group.name}</h3>
          <a className="team-text-link" href={group.link[1]} onClick={finish}>{group.link[0]} →</a>
        </div>
        <ul>{group.items.map(([title, steps]) => <li key={title}>
          <strong>{title}</strong>
          <p>{steps}</p>
        </li>)}</ul>
      </section>)}
    </div>
  </dialog>;
}

export function GuideButton({ account, initial = '오늘 계획', onDone }: {
  account: Account; initial?: string; onDone?: () => void;
}) {
  const [open, setOpen] = useState(false);
  return <>
    <button type="button" className="team-primary" aria-haspopup="dialog"
      onClick={() => setOpen(true)}>이용 방법 보기</button>
    {open && <GuideDialog account={account} initial={initial}
      finish={() => { setOpen(false); onDone?.(); }} />}
  </>;
}

const entryTopics: Record<string, string> = {
  invite: '모임 참여', detail: '모임 참여', meeting: '통화와 발표', friends: '친구 채팅',
  profile: '계정과 내 데이터', support: '고객센터', notifications: '알림과 설치', inbox: '알림과 설치',
};

export function FirstGuide({ account, active, kind }: { account: Account; active: boolean; kind: string }) {
  // TeamWorkspace is keyed by account. Reuse the claim across effect replays and session checks.
  const claim = useRef<Promise<boolean> | null>(null);
  const [welcome, setWelcome] = useState(false);
  const [dismissed, setDismissed] = useState(false);
  const firstKind = useRef(kind);
  useEffect(() => {
    if (!active || (!account.guidePending && !claim.current)) return;
    let current = true;
    claim.current ??= write('/api/me/first-guide', account.id, new AbortController().signal, { method: 'POST' })
      .then(response => response.json()).then(value => value === true).catch(() => false);
    claim.current.then(show => { if (current) setWelcome(show); });
    return () => { current = false; };
  }, [account.id, account.guidePending, active]);
  useEffect(() => {
    if (kind !== firstKind.current) setDismissed(true);
  }, [kind]);
  if (!active || !welcome || dismissed || kind !== firstKind.current) return null;
  const finish = () => setDismissed(true);
  const invite = kind === 'invite';
  return <section className="team-card first-guide" aria-label="첫 이용 안내">
    <h2>{invite ? '초대받은 팀에 참여해 볼까요?' : '오늘, 공유함 시작하기'}</h2>
    <p>{invite
      ? '아래에서 계정을 확인하고 초대를 수락하세요. 팀의 현재 회차에서 맡은 준비를 내 오늘에 담을 수 있어요.'
      : <PlannerIntro />}</p>
    <div className="team-actions">
      <GuideButton account={account} initial={entryTopics[kind]} onDone={finish} />
      <button className="team-text-button" type="button" onClick={finish}>건너뛰기</button>
    </div>
    <small>프로필 설정 → 도움말에서 언제든 다시 볼 수 있어요.</small>
  </section>;
}
