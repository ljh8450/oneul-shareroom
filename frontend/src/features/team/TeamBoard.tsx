import { ChoiceBar } from '../../shared/ui/ChoiceBar';
import { useEffect, useCallback, useRef, useState } from 'react';
import { readTeamJson, write } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';
import { RequestError } from '../../shared/ui/RequestError';
import { teamApiPath, type TeamMember } from './teamApi';
import { teamPath } from '../../teamEntry';
import { RichText } from '../RichText';
import './board.css';

const labels = { TODO: '예정', DOING: '진행 중', DONE: '완료' };
type Goal = { id: string | null; title: string; notes: string; state: keyof typeof labels;
  due: string | null; owner: string; version: number; achieved?: boolean };
const states = (Object.keys(labels) as Goal['state'][]).map(id => ({ id, label: labels[id] }));

function nextDay(day: string) {
  const next = new Date(day + 'T00:00:00Z');
  next.setUTCDate(next.getUTCDate() + 1);
  return next.toISOString().slice(0, 10);
}

type Board = { today: string; goals: Goal[];
  links: { id: string; name: string; accepted: boolean; incoming: boolean }[];
  cheers: { author: string | null; partner: string | null; target: string | null; phrase: string; day: string }[] };

export function TeamBoard({ teamId, accountId, members, active, checkSession, memberLabel }: {
  teamId: string; accountId: string; members: TeamMember[]; active: boolean;
  checkSession: () => void; memberLabel: (m: TeamMember) => string;
}) {
  const path = teamApiPath(teamId) + '/board';
  const read = useCallback((signal: AbortSignal) => readTeamJson<Board>(path, signal), [path]);
  const query = useTeamQuery(read, active, checkSession, true);
  const action = useTeamAction(checkSession);
  const [tab, select] = useState(location.hash === '#cheers' ? '응원' : '업무');
  const [draft, edit] = useState<Goal | null>(null);
  const [filter, filterBy] = useState<Goal['state'] | ''>('');
  const [mine, setMine] = useState(false);
  const list = useRef<HTMLDivElement>(null);
  const returnTo = useRef<string | null>(null);
  const title = useRef<HTMLInputElement>(null);
  const editorHeading = useRef<HTMLHeadingElement>(null);
  const editing = draft !== null;
  const changingGoal = !!draft?.id;
  const focusEditor = useRef(false);
  useEffect(() => {
    if (action.busy || query.checking) return;
    if (editing && focusEditor.current) {
      focusEditor.current = false;
      // On phones editing a status or date should not summon the keyboard.
      const focusHeading = changingGoal && matchMedia('(max-width: 640px)').matches;
      const target = focusHeading ? editorHeading.current : title.current;
      target?.focus({ preventScroll: true });
      target?.scrollIntoView({ block: focusHeading ? 'start' : 'center' });
    } else if (returnTo.current != null && list.current) {
      const button = Array.from(list.current.querySelectorAll('button')).find(
        node => node.dataset.goal === returnTo.current) ?? list.current.querySelector<HTMLButtonElement>('.team-primary');
      button?.focus({ preventScroll: true });
      button?.scrollIntoView({ block: 'center' });
      returnTo.current = null;
    }
  }, [editing, changingGoal, action.busy, query.checking]);
  const [target, choose] = useState('');
  const [phrase, say] = useState('응원해요');
  const [cooldowns, setCooldowns] = useState<Record<string, number>>({});
  useEffect(() => {
    const expirations = Object.values(cooldowns);
    if (!expirations.length) return;
    const timer = window.setTimeout(() => {
      const now = performance.now();
      setCooldowns(previous => Object.fromEntries(Object.entries(previous).filter(([, until]) => until > now)));
    }, Math.max(1, Math.ceil(Math.min(...expirations) - performance.now())));
    return () => clearTimeout(timer);
  }, [cooldowns]);
  const cooling = !!cooldowns[target];
  const [partner, connect] = useState('');
  const [notice, notify] = useState('');
  const me = members.find(m => m.accountId === accountId);
  const name = (id: string | null) => {
    const found = members.find(m => m.membershipId === id);
    return found ? memberLabel(found) : '이전 멤버';
  };
  const pending = useRef<{ payload: string; key: string } | null>(null);
  function submit(body: object, message: string) {
    const payload = JSON.stringify(body);
    if (pending.current?.payload !== payload) pending.current = { payload, key: crypto.randomUUID() };
    const key = pending.current.key;
    notify('');
    void action.run(async signal => {
      await write(path, accountId, signal, { method: 'POST', headers: { 'Idempotency-Key': key },
        body: payload });
      if (!signal.aborted) {
        pending.current = null;
        if ('action' in body && (body.action === 'send' || body.action === 'cheer')) {
          const until = performance.now() + 3000;
          setCooldowns(previous => ({ ...previous, [target]: until }));
        }
        if (draft) {
          if (filter && draft.state !== filter) filterBy('');
          if (mine && draft.owner !== me?.membershipId) setMine(false);
        }
        edit(null);
        connect('');
        notify(message);
        query.reload();
      }
    });
  }
  if (!active || !me) return null;
  if (query.result.kind !== 'ready') return <section className="team-card">{query.result.kind === 'error'
    ? <><RequestError error={query.result.error} /><button onClick={query.reload}>다시 시도</button></> : '업무를 불러오는 중…'}</section>;
  const { goals, links, cheers, today } = query.result.data;
  const done = goals.filter(g => g.state === 'DONE').length;
  const achieved = goals.filter(g => g.achieved);
  const assigned = goals.filter(g => g.owner === me.membershipId);
  const scope = mine ? assigned : goals;
  const visible = scope.filter(g => !filter || g.state === filter);
  const tomorrow = nextDay(today);
  function start(goal: Goal) {
    focusEditor.current = true;
    returnTo.current = goal.id ?? '';
    notify('');
    action.setError(null);
    edit(goal);
  }
  const others = members.filter(m => m !== me);
  const leader = me.role === 'LEADER';
  const tabs = ['업무','응원','이번 주',...(leader ? ['팀 연결'] : [])];
  return <section className="team-card board" aria-label="팀 업무와 응원">
    <div className="team-actions"><h2>팀 업무와 응원</h2>
      <button className="team-text-button" disabled={action.busy} onClick={query.reload}>새로고침</button></div>
    <fieldset className="meeting-plain meeting-fields" disabled={action.busy || query.checking || !!query.result.refreshFailure}>
      {!draft && <div className="board-tabs">{tabs.map(t => <button key={t} aria-pressed={tab === t}
        onClick={() => { select(t); notify(''); action.setError(null); }}>{t}</button>)}</div>}
      {notice && <p role="status">{notice}</p>}
      {tab === '업무' && (draft ? <form className="meeting-fields" onSubmit={e => {
        e.preventDefault();
        submit({ ...draft, action: 'goal', due: draft.due ?? '' }, draft.state === 'DONE' ? '목표 달성! 수고했어요.' : '업무를 저장했어요.');
      }}>
        <h3 ref={editorHeading} tabIndex={-1}>{draft.id ? '업무 수정' : '업무 추가'}</h3>
        <label>업무 제목<input ref={title} required maxLength={120} value={draft.title} onChange={e => edit({...draft,title:e.target.value})} /></label>
        <div className="board-fields">
          <label>담당자<select required value={members.some(m => m.membershipId === draft.owner) ? draft.owner : ''}
            onChange={e => edit({...draft,owner:e.target.value})}>
            <option value="" disabled>담당자 선택</option>
            {members.map(m => <option key={m.membershipId} value={m.membershipId}>{memberLabel(m)}</option>)}</select></label>
          <div className="board-status">진행 상태
            <ChoiceBar label="진행 상태" value={draft.state} options={states}
              onChoose={state => edit({ ...draft, state })} />
          </div>
        </div>
        <div className="board-fields">
          <label>기한 (선택)<input type="date" value={draft.due ?? ''} onChange={e => edit({...draft,due:e.target.value})} /></label>
          <ChoiceBar label="기한 빠른 선택" value={draft.due ?? ''} options={[
            { id: '', label: '기한 없음' }, { id: today, label: '오늘' }, { id: tomorrow, label: '내일' },
          ]} onChoose={due => edit({ ...draft, due })} />
        </div>
        <label>메모 · 마크다운 지원<textarea rows={3} maxLength={2000} value={draft.notes} onChange={e => edit({...draft,notes:e.target.value})} /></label>
        <div className="team-actions"><button className="team-primary" disabled={!draft.title.trim()}>업무 저장</button>
          <button type="button" className="team-secondary" onClick={() => { edit(null); action.setError(null); }}>취소</button></div>
      </form> : <div className="board-list" ref={list}>
        <div className="board-toolbar">
          <ChoiceBar label="업무 상태 필터" value={filter} onChoose={filterBy} options={[
            { id: '', label: '전체', count: scope.length },
            ...states.map(state => ({ ...state, count: scope.filter(g => g.state === state.id).length })),
          ]} />
          <label className="today-check"><input type="checkbox" checked={mine}
            onChange={e => setMine(e.target.checked)} />내 담당만 {assigned.length}</label>
          <button className="team-primary" type="button" onClick={() => start({
            id: null, title: '', notes: '', due: '', state: 'TODO', owner: me.membershipId, version: 0,
          })}>업무 추가</button>
        </div>
        {!visible.length && <p role="status">{goals.length ? '조건에 맞는 업무가 없어요.' : '등록된 업무가 없어요.'}
          {(filter || mine) && <button className="team-text-button" type="button"
            onClick={() => { filterBy(''); setMine(false); }}>전체 업무 보기</button>}
        </p>}
        {visible.map(g => <article key={g.id} className="board-goal">
          <div className="goal-heading"><span className="goal-state" data-state={g.state}>{labels[g.state]}</span>
            <strong>{g.title}</strong></div>
          <button className="team-text-button" type="button" data-goal={g.id} aria-label={g.title + ' 수정'}
            onClick={() => start(g)}>수정</button>
          <div className="goal-meta team-meta"><span>담당 {name(g.owner)}</span>
            {g.due && <time dateTime={g.due} className={g.due < today && g.state !== 'DONE' ? 'team-error' : undefined}>
              {g.due < today && g.state !== 'DONE' ? '기한 지남' : '기한'} · {g.due}
              {g.due === today ? ' (오늘)' : g.due === tomorrow ? ' (내일)' : ''}
            </time>}
          </div>
          {g.notes && <RichText text={g.notes} />}
        </article>)}
      </div>)}
      {tab === '응원' && <>
        <label>받는 사람 또는 팀<select value={target} onChange={e => choose(e.target.value)}>
          <option value="">대상 선택</option>
          {others.map(m => <option key={m.membershipId} value={m.membershipId}>{memberLabel(m)}</option>)}
          {leader && links.filter(l => l.accepted).map(l => <option key={l.id} value={'team/'+l.id}>팀 · {l.name}</option>)}
        </select></label>
        <div className="board-tabs">{['응원해요','고마워요','달성을 축하해요'].map(p =>
          <button key={p} aria-pressed={phrase === p} onClick={() => say(p)}>{p}</button>)}</div>
        <p className="team-meta">받는 팀 모두에게 보여요. 같은 대상에게는 3초 뒤 다시 보낼 수 있어요.</p>
        <button className="team-primary" disabled={!target || action.busy || cooling} onClick={() => submit(target.startsWith('team/')
          ? {action:'send',partner:target.slice(5),phrase} : {action:'cheer',target,phrase}, '응원을 보냈어요.')}>{target && cooling ? '보냈어요 · 잠시만요' : '응원 보내기'}</button>
        <h3>이번 주 받은 응원 · {cheers.length}</h3>
        {cheers.map((c,i) => <article key={i}><strong>{c.phrase}</strong>
          <p>{c.partner ?? name(c.author)} → {c.target ? name(c.target) : '우리 팀'} · {c.day}</p></article>)}
      </>}
      {tab === '이번 주' && <div className="board-week"><h3>이번 주 달성 {achieved.length}건 · 받은 응원 {cheers.length}건</h3>
        <p>월요일부터 오늘까지 · 서울 기준</p>
        <progress aria-label="전체 달성률" value={done} max={goals.length || 1} />
        <p>{done && done === goals.length ? '모든 목표를 달성했어요! ' : ''}전체 {goals.length}건 중 {done}건 완료</p>
        {achieved.map(g => <p key={g.id}>✓ {g.title} · {name(g.owner)}</p>)}</div>}
      {leader && tab === '팀 연결' && <>
        <p>상대 팀장에게 우리 팀 주소를 보내세요. 연결을 수락하면 팀 이름과 응원 문구만 공유해요.</p>
        <button className="team-secondary" type="button" onClick={async () => {
          try { await navigator.clipboard.writeText(location.origin + teamPath(teamId)); notify('팀 주소를 복사했어요.'); }
          catch { notify('브라우저 주소창에서 이 팀의 주소를 복사해 주세요.'); }
        }}>우리 팀 주소 복사</button>
        <label>상대 팀 주소<input value={partner ? '상대 팀 주소 확인됨' : ''} autoComplete="off"
          placeholder="받은 팀 주소 붙여넣기" onChange={event => {
            const value = event.target.value.trim();
            const path = value.startsWith(location.origin + '/') ? value.slice(location.origin.length) : '';
            const id = /^\/teams\/([a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12})(?:#.*)?$/i.exec(path)?.[1];
            connect(id ?? '');
            notify(!value ? '' : !id ? '우리 서비스의 팀 주소를 붙여넣어 주세요.' : id === teamId ? '우리 팀 주소예요.' : '');
          }}/></label>
        {partner && <button className="team-text-button" type="button" onClick={() => {connect('');notify('');}}>다시 입력</button>}
        <button className="team-primary" disabled={!partner || partner === teamId}
          onClick={() => submit({action:'request',partner},'상대 팀에 요청했어요.')}>연결 요청</button>
        {links.map(l => <article key={l.id}><strong>{l.name}</strong>
          <div className="team-actions">{!l.accepted && l.incoming && <button className="team-primary"
            onClick={() => submit({action:'accept',partner:l.id},'연결했어요.')}>수락</button>}
          <button className="team-secondary" onClick={() => { choose(''); submit({action:'unlink',partner:l.id},'연결을 종료했어요.'); }}>
            {l.accepted ? '연결 해제' : l.incoming ? '거절' : '요청 취소'}</button></div></article>)}
      </>}
    </fieldset>
    <RequestError error={action.error || query.result.refreshFailure?.error} />
    {draft && action.error != null && <p>다른 사람이 먼저 수정했다면 메모를 복사한 뒤 취소하고 새로고침해 주세요.</p>}
  </section>;
}
