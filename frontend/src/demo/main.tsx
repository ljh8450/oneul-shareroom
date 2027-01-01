import { useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { createRoot } from 'react-dom/client';
import { flushSync } from 'react-dom';
import { MobileCode } from './MobileCode';
import { MobileIcon } from '../MobileIcon';
import wordmark from '/icons/wordmark.svg?raw';
import { Editor, Review, Sheet } from './Sheets';
import { ClockIcon, Focus, Today, clockText, svgImage } from './Views';
import { duration, finish, isTask, key, loadDemo, planSample, remaining, sample, seoulDay, shift, takePreparation, team, type Item, type Plan } from './planner';
import { DemoPlanner, type Detail } from './DemoPlanner';
import { DemoTeams } from './DemoTeams';
import { DemoFriends } from './DemoFriends';
import { DemoInbox } from './DemoInbox';
import { ExamplesBar, initial, type Controls, type View } from './SocialControls';
import { defaultUnread, example, examples, type Mode, type SocialPage } from './social';
import './demo.css';
import './social.css';
import './schedule.css';

type LinkedPage = '일정' | SocialPage;
type Page = '오늘' | '집중' | LinkedPage;
const links: Record<LinkedPage, string> = { '일정': '#planner', '팀': '#teams', '친구': '#friends', '알림함': '#inbox' };
function destination(): Page {
  return (Object.keys(links) as LinkedPage[]).find(name => links[name] === location.hash) ?? '오늘';
}
const startingViews = { '데이터 없음': initial, '보통': initial, '많음': initial };
type Panel = 'guide' | 'reset' | 'edit' | 'review' | 'stop' | 'qr';
const offline = location.protocol === 'file:';
const inApp = !offline && location.pathname === '/demo.html';
const canScan = !offline && !['localhost', '127.0.0.1', '[::1]'].includes(location.hostname);
const narrow = matchMedia('(max-width: 900px)');
function watchWidth(changed: () => void) {
  narrow.addEventListener('change', changed);
  return () => narrow.removeEventListener('change', changed);
}

function DemoApp() {
  const desktop = useSyncExternalStore(watchWidth, () => !narrow.matches);
  const logo = useMemo(() => desktop && svgImage(wordmark), [desktop]);
  const [data, setData] = useState(loadDemo);
  const [now, setNow] = useState(Date.now);
  const today = seoulDay(now);
  const [selected, setSelected] = useState<string>();
  const day = selected ?? today;
  const [page, setPage] = useState<Page>(destination);
  const planner = page === '일정';
  const [planMode, setPlanMode] = useState<Mode>('보통');
  const [detail, setDetail] = useState<Detail>('일정표');
  const variant = planner && planMode !== '보통' ? planMode : null;
  const alternative = useMemo(() => variant ? data.plans?.[variant] ?? planSample(variant, today) : null,
    [data.plans, variant, today]);
  const plan = alternative ?? data;
  const [mode, setMode] = useState<Mode>('보통');
  const [views, setViews] = useState<Record<Mode, View>>(startingViews);
  const social = page !== '오늘' && page !== '집중';
  const contacts = social && !planner;
  const current = useMemo(() => data.examples?.[mode] ?? (contacts ? example(mode) : undefined),
    [data.examples, contacts, mode]);
  const unread = current ? current.notices.filter(n => n.unread).length : defaultUnread(mode);
  const [panel, setPanel] = useState<Panel>();
  const [edited, setEdited] = useState<Item>();
  const [event, setEvent] = useState(false);
  const [recent, setRecent] = useState<string>();
  const [choice, setChoice] = useState<string>();
  const [memoryOnly, setMemoryOnly] = useState(false);
  const [toast, setToast] = useState('');
  const timeout = useRef<number | undefined>(undefined);
  const screen = useRef<HTMLDivElement>(null);
  const taken = data.items.find(item => item.kind === 'prep');
  const tasks = page === '집중' ? data.items.filter(item => isTask(item) && item.date === today) : [];
  const task = tasks.find(item => choice === undefined ? !item.done : item.id === choice);
  const left = remaining(data.timer, now);

  useLayoutEffect(() => {
    if (panel) setRecent(undefined);
    else if (recent) screen.current?.querySelector('[data-recent]')?.scrollIntoView({ block: 'nearest' });
  }, [recent, panel]);

  useEffect(() => {
    try {
      sessionStorage.setItem(key, JSON.stringify(data));
      setMemoryOnly(false);
    } catch {
      try { sessionStorage.removeItem(key); } catch { /* Unavailable in some local file browsers. */ }
      setMemoryOnly(true);
    }
  }, [data]);

  function notify(text: string) {
    setToast(text);
    clearTimeout(timeout.current);
    timeout.current = window.setTimeout(() => setToast(''), 2600);
  }

  useEffect(() => {
    const deadline = data.timer?.end;
    function update() {
      const at = Date.now();
      if (deadline || seoulDay(at) !== today) setNow(at);
    }
    const id = window.setInterval(update, deadline ? 500 : 15000);
    document.addEventListener('visibilitychange', update);
    window.addEventListener('pageshow', update);
    return () => {
      clearInterval(id);
      document.removeEventListener('visibilitychange', update);
      window.removeEventListener('pageshow', update);
    };
  }, [data.timer?.end, today]);

  useEffect(() => {
    if (data.timer?.end && left === 0) {
      const date = seoulDay(data.timer.end);
      setData(previous => finish(previous, date));
      setPanel(p => p === 'stop' ? undefined : p);
      notify('25분 집중을 기록했어요.');
    }
  }, [data.timer, left]);

  useEffect(() => {
    function sync() {
      setPage(destination());
      setPanel(undefined);
      setToast('');
      screen.current?.scrollTo(0, 0);
    }
    window.addEventListener('hashchange', sync);
    return () => window.removeEventListener('hashchange', sync);
  }, []);

  function close() { setPanel(undefined); }
  function go(next: Page, date?: string, reveal?: string) {
    close();
    setToast('');
    setRecent(reveal);
    setPage(next);
    if (next === '오늘' || next === '일정' && date) setSelected(date === today ? undefined : date);
    if (next === '일정' && (reveal || !planner)) setDetail('일정표');
    const hash = next === '오늘' || next === '집중' ? '' : links[next];
    if (location.hash !== hash) {
      try { history.pushState(null, '', hash || location.href.split('#')[0]); }
      catch { /* Some file viewers disallow history changes. In-page navigation still works. */ }
    }
    screen.current?.scrollTo(0, 0);
  }
  function openStudy() {
    const source = mode === '데이터 없음' ? '보통' : mode;
    setMode(source);
    setViews({ ...views, [source]: { ...views[source], team, tab: '회차' } });
    go('팀');
  }
  const controls: Controls = {
    // The three social screens only receive controls while contacts is true.
    data: current!,
    view: views[mode],
    save(next, feedback) {
      // Keep the existing three-mode snapshot format from the first social edit onward.
      setData(previous => ({ ...previous, examples: { ...(previous.examples ?? examples()), [mode]: next } }));
      if (feedback) notify(feedback);
    },
    show(changes, next) {
      setViews(previous => ({ ...previous, [mode]: { ...previous[mode], ...changes } }));
      if (next && next !== page) go(next);
      else if (next || changes.chat !== undefined) screen.current?.scrollTo(0, 0);
    },
  };
  function edit(item?: Item, asEvent = false) {
    setEdited(item);
    setEvent(asEvent);
    setPanel('edit');
  }
  function savePlan(changes: Partial<Plan>, added = false) {
    setData(previous => variant && alternative
      ? { ...previous, plans: { ...previous.plans, [variant]: { ...alternative, ...changes } } }
      : { ...previous, ...changes, added: previous.added || added });
  }
  const actions = {
    day, today, recent, edit, openTeam: openStudy,
    toggle: (item: Item) => savePlan({ items: plan.items.map(i => i.id === item.id ? { ...i, done: !i.done } : i) }),
  };
  function openFocus(id?: string) {
    setChoice(id);
    go('집중');
    if (data.timer && id && data.timer.task !== id) notify('진행 중인 집중을 먼저 마쳐 주세요.');
  }
  function toggleTimer() {
    const at = Date.now();
    setNow(at);
    const timer = data.timer;
    if (timer && remaining(timer, at) === 0) return;
    setData({ ...data, timer: timer
      ? { ...timer, remaining: remaining(timer, at), end: timer.end ? 0 : at + timer.remaining }
      : { task: task?.id ?? '', title: task?.title ?? '자유 집중', end: at + duration, remaining: duration } });
  }

  const guiding = desktop || panel === 'guide';
  const completed = [data.added, !!taken, !!data.lastSession];
  const count = completed.filter(Boolean).length;
  function step(done: boolean, icon: React.ReactNode, title: string, detail: string, run: () => void) {
    return <button className="step" onClick={run}>
      <span className="symbol">{icon}</span>
      <span><b>{title}</b><small>{detail}</small></span>
      {done ? <span className="success" aria-label="체험 완료">✓</span> : <MobileIcon name="right" />}
    </button>;
  }
  const guide = guiding && <div className="guide">
    <div className="row">
      <strong>{count === completed.length ? '모두 체험했어요!' : '체험 가이드'}</strong>
      <span>{count} / {completed.length}</span>
    </div>
    {step(completed[0], <MobileIcon name="today" />, '할 일이나 약속 추가하기', '화면 아래 + 버튼으로 하루를 계획해요.',
      () => { go('오늘'); edit(); })}
    {step(completed[1], <MobileIcon name="team" />, '팀 준비를 오늘에 담기', '스터디에서 맡은 일을 내 목록으로 가져와요.', openStudy)}
    {step(completed[2], <ClockIcon />, '25분 집중해 보기', '타이머를 시작하고 25분 뒤로 건너뛰어요.',
      () => openFocus(taken?.date === today ? taken.id : undefined))}
  </div>;
  const tools = guiding && <div className="tools">
    <button onClick={() => setPanel('reset')}><MobileIcon name="refresh" />체험 초기화</button>
    {canScan && <button className="qr" onClick={() => setPanel('qr')}><MobileIcon name="phone" />휴대폰으로 열기</button>}
    {inApp && <a href="/">로그인 화면 <span aria-hidden="true">↗</span></a>}
  </div>;
  const privacy = memoryOnly ? '저장 공간을 쓸 수 없어 새로고침하면 초기화돼요.' : '입력한 내용은 이 탭에만 저장돼요.';
  const intro = guiding && <p>테스트 계정 <b>‘하루’</b>로 자유롭게 둘러보세요.<br />{privacy}</p>;
  function nav(name: Page, icon: React.ReactNode) {
    return <button aria-current={page === name ? 'page' : undefined} aria-label={name}
      aria-describedby={name === '알림함' && unread ? 'demo-unread' : undefined} onClick={() => {
      if (page === name && name === '팀') controls.show({ team: '' });
      if (page === name && name === '친구') controls.show({ chat: '' });
      go(name);
    }}>
      {icon}{name === '알림함' && unread > 0 && <i id="demo-unread" aria-label={'읽지 않은 알림 ' + unread + '건'}>{unread}</i>}{name}
    </button>;
  }

  return <main className={'showcase' + (social ? ' inspecting' : '')}>
    {logo && <aside>
      <div className="identity"><img className="brand" src={logo} width="660" height="152" alt="오늘, 공유함" /><span>모바일 체험</span></div>
      <h1>나의 계획부터<br /><em>우리의 약속까지.</em></h1>
      {intro}
      {guide}
      {tools}
    </aside>}
    <section className="device" aria-label="모바일 플래너">
      <div className="phone">
        <header className="topbar row">
          <div className="person"><span className="avatar">하</span>하루 <small>테스트 계정</small></div>
          <button className="mobile-guide" onClick={() => setPanel('guide')}>
            <MobileIcon name="checkList" />체험 가이드 {count}/3
          </button>
        </header>
        {memoryOnly && <small className="warn" role="alert">{privacy}</small>}
        {social && <ExamplesBar key={page} planner={planner} mode={planner ? planMode : mode} change={next => {
          if (planner) setPlanMode(next);
          else setMode(next);
          setRecent(undefined);
          setToast('');
          screen.current?.scrollTo(0, 0);
        }} reset={() => {
          if (planner) {
            if (variant) savePlan(planSample(variant, today));
            else {
              setData({ ...sample(today), examples: data.examples, plans: data.plans });
              setChoice(undefined);
            }
            go('일정', today);
            notify('이 예시를 초기화했어요.');
          } else {
            controls.save(example(mode), '이 예시를 초기화했어요.');
            controls.show(initial, page);
          }
        }} />}
        <div className="content" ref={screen}>
          {page === '오늘' && <Today {...actions} data={data} select={date => go('오늘', date)}
            review={() => setPanel('review')} focus={() => openFocus()} />}
          {planner && <DemoPlanner {...actions} data={plan} detail={detail} show={setDetail}
            select={date => { setSelected(date === today ? undefined : date); setRecent(undefined); }}
            review={() => setPanel('review')} />}
          {page === '팀' && <DemoTeams key={mode} {...controls} meeting={data.items.find(item => item.kind === 'meeting')!} taken={taken} take={() => {
            setData(takePreparation(data, today));
            go('오늘', taken?.date, 'prep');
            if (!taken) notify('내 준비를 오늘에 담았어요.');
          }} />}
          {page === '친구' && <DemoFriends key={mode} {...controls} />}
          {page === '집중' && <Focus data={data} left={left} tasks={tasks} task={task} choose={setChoice}
            today={today} toggle={toggleTimer} stop={() => setPanel('stop')}
            finish={() => { setData(previous => finish(previous, today)); notify('체험 기록에 25분을 더했어요.'); }} />}
          {page === '알림함' && <DemoInbox {...controls} />}
        </div>
        {data.timer && page !== '집중' && <button className="mini" onClick={() => go('집중')}>
          <ClockIcon />{data.timer.end ? '집중 중' : '일시정지'} · {clockText(left)}<MobileIcon name="right" />
        </button>}
        <nav aria-label="주요 메뉴">
          {nav('오늘', <MobileIcon name="today" />)}
          {nav('일정', <MobileIcon name="checkList" />)}
          {nav('팀', <MobileIcon name="team" />)}
          <button className="add" aria-label="할 일 또는 약속 추가" onClick={() => edit()}><MobileIcon name="plus" /></button>
          {nav('친구', <MobileIcon name="chat" />)}
          {nav('집중', <ClockIcon />)}
          {nav('알림함', <MobileIcon name="bell" />)}
        </nav>
        <div role="status" className="toast">{toast}</div>
      </div>
    </section>
    {panel === 'guide' && <Sheet title="오늘, 공유함" close={close}>
      {intro}{guide}
      <small className="swipe-hint">오늘 화면에서 날짜 줄을 좌우로 밀면 주가 바뀌어요.</small>
      <p>‘보통’ 일정은 오늘과 연결돼요. 일정·팀·친구·알림함은 예시별로 저장하고, 초대와 대화는 전송하지 않아요.</p>
      {tools}
    </Sheet>}
    {panel === 'qr' && <Sheet title="휴대폰으로 열기" close={close}>
      <p>QR 코드를 스캔하면 휴대폰에서 새 예시로 시작해요.</p>
      <MobileCode url={location.origin + location.pathname + (social ? links[page] : '')} />
    </Sheet>}
    {panel === 'reset' && <Sheet title="처음부터 체험할까요?" close={close}>
      <p>이 탭의 일정, 메모와 집중 기록, 팀·친구·알림함의 모든 변경을 지우고 처음으로 돌아가요.</p>
      <div className="actions">
        <button className="secondary" onClick={close}>취소</button>
        <button className="primary" onClick={() => {
          // Invalidate the old session before a reload can race the storage effect.
          try { sessionStorage.removeItem(key); } catch { /* memory-only tab */ }
          setData(sample(today)); setViews(startingViews); setMode('보통'); setPlanMode('보통');
          setChoice(undefined); setEdited(undefined); go('오늘'); notify('예시 데이터로 돌아왔어요.');
        }}>초기화하기</button>
      </div>
    </Sheet>}
    {panel === 'stop' && <Sheet title="집중을 그만할까요?" close={close}>
      <p>이번 타이머는 기록에 남지 않아요.</p>
      <div className="actions">
        <button className="secondary" onClick={close}>취소</button>
        <button className="primary" onClick={() => { setData({ ...data, timer: null }); close(); }}>집중 종료</button>
      </div>
    </Sheet>}
    {panel === 'edit' && <Editor original={edited} event={event} date={page === '오늘' || planner ? day : today} close={close}
      focus={!variant && edited?.date === today ? item => openFocus(item.id) : undefined}
      save={item => {
        const items = edited ? plan.items.map(i => i.id === item.id ? item : i) : [item, ...plan.items];
        savePlan({ items }, !edited);
        go(planner ? '일정' : '오늘', item.date, item.id);
        notify(edited ? '변경 사항을 저장했어요.' : isTask(item) ? '할 일을 추가했어요.' : '약속을 추가했어요.');
      }}
      remove={item => {
        savePlan({ items: plan.items.filter(i => i.id !== item.id) });
        close();
        notify('삭제했어요.');
      }} />}
    {panel === 'review' && <Review date={day} items={plan.items.filter(i => i.date === day && isTask(i))}
      note={plan.reviews[day] ?? ''} close={close} save={(note, moved) => {
        const next = shift(day, 1);
        savePlan({ reviews: { ...plan.reviews, [day]: note },
          items: plan.items.map(i => moved.includes(i.id) ? { ...i, date: next } : i) });
        if (moved.length) go(planner ? '일정' : '오늘', next, moved[0]);
        else close();
        notify(moved.length ? '선택한 일을 다음 날로 옮겼어요.' : '회고를 저장했어요.');
      }} />}
  </main>;
}

// The document is otherwise empty. Mount the interactive view in the same turn as the entry module.
const root = createRoot(document.getElementById('root')!);
flushSync(() => root.render(<DemoApp />));
