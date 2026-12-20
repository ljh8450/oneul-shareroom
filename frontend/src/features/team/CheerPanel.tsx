import { useEffect, useRef, useState } from 'react';
import { TeamApiError } from '../../shared/api/http';
import { ChoiceBar } from '../../shared/ui/ChoiceBar';
import { RequestError } from '../../shared/ui/RequestError';
import { toInputTime } from '../../shared/ui/SeoulDate';
import './cheers.css';

export type Cheer = {
  id: string; author: string | null; partner: string | null; target: string | null;
  phrase: string; day: string; sentAt: string; reactionCount: number; reacted: boolean; canReact: boolean;
};

type Props = {
  today: string; me: string; name: (id: string | null) => string;
  cheers: Cheer[]; sentCheers?: Cheer[]; linkedCheer?: Cheer | null; cheerId?: string;
  recipients: { id: string; label: string }[]; target: string; choose: (id: string) => void;
  phrase: string; say: (phrase: string) => void; until?: number;
  notice: string; error: unknown; busy: boolean; clear: () => void;
  submit: (body: object, message: string) => void;
};

const phrases = ['응원해요', '달성을 축하해요'];
const icons = {
  spark: 'M10 4l2.4 6.6L19 13l-6.6 2.4L10 22l-2.4-6.6L1 13l6.6-2.4L10 4ZM19 2v6m-3-3h6',
  trophy: 'M6 3h12v6a6 6 0 0 1-12 0V3Zm0 2H2v2q0 5 5 5m11-7h4v2q0 5-5 5m-5 3v6m-5 0h10',
  send: 'M21 3 3 10l7 4 4 7 7-18Zm-11 11L21 3',
  heart: 'M12 21C8 17.5 2 13 2 8a5.5 5.5 0 0 1 10-3 5.5 5.5 0 0 1 10 3c0 5-6 9.5-10 13Z',
};
function Icon({ name }: { name: keyof typeof icons }) {
  return <svg aria-hidden="true" width="19" height="19" viewBox="0 0 24 24" fill="none"
    stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><path d={icons[name]} /></svg>;
}

function CheerTime({ cheer, today }: { cheer: Cheer; today: string }) {
  const local = toInputTime(cheer.sentAt);
  if (!local) return <time dateTime={cheer.day}>{cheer.day}</time>;
  const date = local.slice(0, 10);
  const day = date === today ? '오늘' : Number(date.slice(5, 7)) + '월 ' + Number(date.slice(8)) + '일';
  const full = local.replace('T', ' ') + ' 서울';
  return <time dateTime={cheer.sentAt} title={full} aria-label={full}>{day} {local.slice(11)}</time>;
}

function SendLabel({ until }: { until?: number }) {
  const [now, setNow] = useState(() => performance.now());
  useEffect(() => {
    if (!until) return;
    setNow(performance.now());
    const timer = window.setInterval(() => setNow(performance.now()), 250);
    return () => clearInterval(timer);
  }, [until]);
  return until ? <>보냈어요 · {Math.max(1, Math.ceil((until - now) / 1000))}초 뒤 다시 보내기</>
    : <><Icon name="send" />응원 보내기</>;
}

export function CheerPanel({ today, me, name, cheers, sentCheers = [], linkedCheer, cheerId,
  recipients, target, choose, phrase, say, until, notice, error, busy, clear, submit }: Props) {
  const [filter, setFilter] = useState('all');
  const [reactionId, setReactionId] = useState<string>();
  const confirmation = useRef<HTMLDivElement>(null);
  const returnFocus = useRef<{ button: HTMLButtonElement; before: Cheer[] } | null>(null);
  useEffect(() => {
    const pending = returnFocus.current;
    // The write finishes before the refreshed board arrives and enables the controls.
    if (!pending || busy || (!error && pending.before === cheers)) return;
    returnFocus.current = null;
    if (document.activeElement !== document.body && document.activeElement !== pending.button) return;
    const control = confirmation.current ?? pending.button;
    control.focus({ preventScroll: true });
    control.scrollIntoView({ block: 'nearest' });
  }, [busy, cheers, error]);
  const recipient = recipients.find(r => r.id === target);
  const external = target.startsWith('team/');
  const weekly = [...cheers, ...sentCheers].sort((a, b) => Date.parse(b.sentAt) - Date.parse(a.sentAt));
  const received = cheers.filter(c => c.target === me || !c.target);
  const externalSent = new Set(sentCheers);
  const sent = weekly.filter(c => c.author === me || externalSent.has(c));
  const visible = filter === 'received' ? received : filter === 'sent' ? sent : weekly;
  const linked = cheerId && (received.find(c => c.id === cheerId) ?? linkedCheer);
  const person = (id: string | null) => id === me ? '나' : name(id);

  function row(cheer: Cheer) {
    const outgoing = externalSent.has(cheer);
    const from = outgoing ? '나' : cheer.partner ?? person(cheer.author);
    const to = outgoing ? cheer.partner : cheer.target ? person(cheer.target) : '우리 팀';
    const highlighted = linked && cheer.id === linked.id;
    const symbol = cheer.phrase === '달성을 축하해요' ? 'trophy' : cheer.phrase === '응원해요' ? 'spark' : 'heart';
    const count = cheer.reactionCount ?? 0;
    const status = '하트 ' + count + '개';
    return <article className="cheer-row" key={cheer.id} tabIndex={highlighted ? -1 : undefined}
      data-linked-cheer={highlighted || undefined} aria-label={from + ' → ' + to + ' · ' + cheer.phrase}>
      <span className={'cheer-symbol ' + symbol}><Icon name={symbol} /></span>
      <div className="cheer-details">
        <div className="cheer-heading"><strong>{cheer.phrase}</strong><CheerTime cheer={cheer} today={today} /></div>
        <div className="cheer-people">{from} → <span className={cheer.target === me ? 'cheer-me' : undefined}>{to}</span></div>
      </div>
      {cheer.canReact ? <button className="cheer-heart" type="button" aria-pressed={cheer.reacted}
        aria-label={from + ' → ' + to + ' · ' + toInputTime(cheer.sentAt).replace('T', ' ') + ' · ' + status + (cheer.reacted ? ' · 하트 취소' : ' · 하트 보내기')}
        title={cheer.reacted ? '하트 취소' : '하트로 고마움 전하기'}
        onClick={event => {
          setReactionId(cheer.id);
          returnFocus.current = { button: event.currentTarget, before: cheers };
          submit({ action: 'react', cheerId: cheer.id, reacted: !cheer.reacted }, '');
        }}><Icon name="heart" />{count}</button>
        : <span className="cheer-total" data-liked={count > 0} aria-label={status} role="img"><Icon name="heart" />{count}</span>}
      {reactionId === cheer.id && error != null && <div className="cheer-failure">
        <span role="alert">하트를 저장하지 못했어요. 다시 누르거나 새로고침해 주세요.</span>
      </div>}
    </article>;
  }

  return <div className="cheers">
    <div className="cheer-compose" role="group" tabIndex={-1}
      aria-label={recipient ? recipient.label + ' · ' + phrase : '응원 작성'}>
      {recipients.length ? <>
        <label>받는 사람 또는 팀<select value={recipient?.id ?? ''}
          onChange={event => { choose(event.target.value); clear(); }}>
          <option value="" disabled>대상 선택</option>
          {recipients.map(r => <option key={r.id} value={r.id}>{r.label}</option>)}
        </select></label>
        <div className="choice-bar cheer-choices" role="group" aria-label="응원 문구">
          {phrases.map((p, index) => <button key={p} type="button" aria-pressed={p === phrase}
            onClick={() => { say(p); clear(); }}><Icon name={index ? 'trophy' : 'spark'} />{p}</button>)}
        </div>
        <div className="cheer-hint">{external ? '상대 팀에는 우리 팀 이름으로 보여요.' : '우리 팀 모두에게 보여요.'} 같은 대상에게는 3초 뒤 다시 보낼 수 있어요.</div>
        <button className="team-primary" type="button" disabled={!recipient || !!until} onClick={event => {
          if (!recipient) return;
          setReactionId(undefined);
          returnFocus.current = { button: event.currentTarget, before: cheers };
          submit(external ? { action: 'send', partner: target.slice(5), phrase } : { action: 'cheer', target, phrase },
            recipient.label + (external ? '에' : ' 님에게') + ' 응원을 보냈어요.');
        }}><SendLabel until={until} /></button>
        {notice && <div ref={confirmation} tabIndex={-1} role="status">{notice}</div>}
        {!reactionId && (error instanceof TeamApiError && error.code === 'VERSION_CONFLICT'
          ? <div className="team-error" role="alert">방금 응원을 보냈어요. 3초 뒤 다시 시도해 주세요.</div>
          : <RequestError error={error} />)}
      </> : <div>함께할 팀원이 생기면 응원을 보낼 수 있어요.</div>}
    </div>
    <div className="cheer-feed">
      {cheerId && !linked && <div tabIndex={-1} data-linked-cheer role="status">알림의 응원을 찾을 수 없어요. 최근 30일 이내에 받은 응원만 열 수 있어요.</div>}
      {linked && !weekly.some(c => c.id === linked.id) && <>
        <h3>알림에서 연 응원</h3>{row(linked)}
      </>}
      <div className="cheer-heading"><h3>이번 주 응원</h3><span>서울 기준</span></div>
      <ChoiceBar label="응원 필터" value={filter} onChoose={setFilter} options={[
        { id: 'all', label: '전체', count: weekly.length },
        { id: 'received', label: '받은 응원', count: received.length },
        { id: 'sent', label: '보낸 응원', count: sent.length },
      ]} />
      {visible.length ? visible.map(row) : <div className="cheer-empty">
        {filter === 'received' ? '이번 주에 나와 우리 팀 앞으로 온 응원이 없어요.'
          : filter === 'sent' ? '이번 주에 보낸 응원이 없어요.' : '이번 주 첫 응원을 기다리고 있어요.'}
      </div>}
    </div>
  </div>;
}
