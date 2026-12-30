import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { QRCodeSVG } from 'qrcode.react';
import { MobileIcon } from '../MobileIcon';
import wordmark from '/icons/wordmark.svg?raw';
import { Editor, Review, Sheet } from './Sheets';
import { ClockIcon, Focus, Inbox, Team, Today, clockText } from './Views';
import { duration, finish, isTask, key, loadDemo, remaining, sample, seoulDay, shift, takePreparation, type Item } from './planner';
import './demo.css';

type Page = '오늘' | '팀' | '집중' | '알림함';
type Panel = 'guide' | 'reset' | 'edit' | 'review' | 'stop' | 'qr';
const offline = location.protocol === 'file:';
const inApp = !offline && location.pathname === '/demo.html';
const canScan = !offline && !['localhost', '127.0.0.1', '[::1]'].includes(location.hostname);
const logo = <img className="brand" src={'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(wordmark)} alt="오늘, 공유함" />;

function DemoApp() {
  const [data, setData] = useState(loadDemo);
  const [now, setNow] = useState(Date.now);
  const today = seoulDay(now);
  const [selected, setSelected] = useState<string>();
  const day = selected ?? today;
  const [page, setPage] = useState<Page>('오늘');
  const [panel, setPanel] = useState<Panel>();
  const [edited, setEdited] = useState<Item>();
  const [recent, setRecent] = useState<string>();
  const [choice, setChoice] = useState<string>();
  const [memoryOnly, setMemoryOnly] = useState(false);
  const [toast, setToast] = useState('');
  const timeout = useRef<number | undefined>(undefined);
  const screen = useRef<HTMLDivElement>(null);
  const taken = data.items.find(item => item.kind === 'prep');
  const meeting = data.items.find(item => item.kind === 'meeting')!;
  const tasks = data.items.filter(item => isTask(item) && item.date === today);
  const task = choice === undefined ? tasks.find(item => !item.done) : tasks.find(item => item.id === choice);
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
    function update() { setNow(Date.now()); }
    const id = window.setInterval(update, data.timer?.end ? 500 : 15000);
    document.addEventListener('visibilitychange', update);
    window.addEventListener('pageshow', update);
    return () => {
      clearInterval(id);
      document.removeEventListener('visibilitychange', update);
      window.removeEventListener('pageshow', update);
    };
  }, [data.timer?.end]);

  useEffect(() => {
    if (data.timer?.end && left === 0) {
      const date = seoulDay(data.timer.end);
      setData(previous => finish(previous, date));
      setPanel(p => p === 'stop' ? undefined : p);
      notify('25분 집중을 기록했어요.');
    }
  }, [data.timer, left]);

  function close() { setPanel(undefined); }
  function go(next: Page, date?: string, reveal?: string) {
    close();
    setToast('');
    setRecent(reveal);
    setPage(next);
    if (next === '오늘') setSelected(date === today ? undefined : date);
    if (next === '팀' && !data.read) setData(previous => ({ ...previous, read: true }));
    screen.current?.scrollTo(0, 0);
  }
  function edit(item?: Item) {
    setEdited(item);
    setPanel('edit');
  }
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

  const steps = [
    { title: '할 일이나 약속 추가하기', detail: '화면 아래 + 버튼으로 하루를 계획해요.', icon: <MobileIcon name="today" />,
      done: data.added, run: () => { go('오늘'); edit(); } },
    { title: '팀 준비를 오늘에 담기', detail: '스터디에서 맡은 일을 내 목록으로 가져와요.', icon: <MobileIcon name="team" />,
      done: !!taken, run: () => go('팀') },
    { title: '25분 집중해 보기', detail: '타이머를 시작하고 25분 뒤로 건너뛰어요.', icon: <ClockIcon />,
      done: !!data.lastSession, run: () => openFocus(taken?.date === today ? taken.id : undefined) },
  ];
  const count = steps.filter(step => step.done).length;
  const guide = <div className="guide">
    <div className="row">
      <strong>{count === steps.length ? '모두 체험했어요!' : '체험 가이드'}</strong>
      <span>{count} / {steps.length}</span>
    </div>
    {steps.map(step => <button className="step" key={step.title} onClick={step.run}>
      <span className="symbol">{step.icon}</span>
      <span><b>{step.title}</b><small>{step.detail}</small></span>
      {step.done ? <span className="success" aria-label="체험 완료">✓</span> : <MobileIcon name="right" />}
    </button>)}
  </div>;
  const tools = <div className="tools">
    <button onClick={() => setPanel('reset')}><MobileIcon name="refresh" />체험 초기화</button>
    {canScan && <button className="qr" onClick={() => setPanel('qr')}><MobileIcon name="phone" />휴대폰으로 열기</button>}
    {inApp && <a href="/">로그인 화면 <span aria-hidden="true">↗</span></a>}
  </div>;
  const privacy = memoryOnly ? '저장 공간을 쓸 수 없어 새로고침하면 초기화돼요.' : '입력한 내용은 이 탭에만 저장돼요.';
  const intro = <p>테스트 계정 <b>‘하루’</b>로 자유롭게 둘러보세요.<br />{privacy}</p>;
  function nav(name: Page, icon: React.ReactNode) {
    return <button aria-current={page === name ? 'page' : undefined} onClick={() => go(name)}>
      {icon}{name === '알림함' && !data.read && <i aria-label="읽지 않은 알림" />}{name}
    </button>;
  }

  return <main className="showcase">
    <aside>
      <div className="identity">{logo}<span>모바일 체험</span></div>
      <h1>나의 계획부터<br /><em>우리의 약속까지.</em></h1>
      {intro}
      {guide}
      {tools}
    </aside>
    <section className="device" aria-label="모바일 플래너">
      <div className="phone">
        <header className="topbar row">
          <div className="person"><span className="avatar">하</span>하루 <small>테스트 계정</small></div>
          <button className="mobile-guide" onClick={() => setPanel('guide')}>
            <MobileIcon name="checkList" />체험 가이드 {count}/3
          </button>
        </header>
        {memoryOnly && <small className="warn">{privacy}</small>}
        <div className="content" ref={screen}>
          {page === '오늘' && <Today data={data} day={day} today={today} recent={recent} edit={edit} select={date => go('오늘', date)}
            toggle={item => setData({ ...data, items: data.items.map(i => i.id === item.id ? { ...i, done: !i.done } : i) })}
            openTeam={() => go('팀')} review={() => setPanel('review')} focus={() => openFocus()} />}
          {page === '팀' && <Team meeting={meeting} taken={taken} take={() => {
            setData(takePreparation(data, today));
            go('오늘', taken?.date, 'prep');
            if (!taken) notify('내 준비를 오늘에 담았어요.');
          }} />}
          {page === '집중' && <Focus data={data} left={left} tasks={tasks} task={task} choose={setChoice}
            today={today} toggle={toggleTimer} stop={() => setPanel('stop')}
            finish={() => { setData(previous => finish(previous, today)); notify('체험 기록에 25분을 더했어요.'); }} />}
          {page === '알림함' && <Inbox read={data.read} open={() => go('팀')} />}
        </div>
        {data.timer && page !== '집중' && <button className="mini" onClick={() => go('집중')}>
          <ClockIcon />{data.timer.end ? '집중 중' : '일시정지'} · {clockText(left)}<MobileIcon name="right" />
        </button>}
        <nav aria-label="주요 메뉴">
          {nav('오늘', <MobileIcon name="today" />)}
          {nav('팀', <MobileIcon name="team" />)}
          <button className="add" aria-label="할 일 또는 약속 추가" onClick={() => edit()}><MobileIcon name="plus" /></button>
          {nav('집중', <ClockIcon />)}
          {nav('알림함', <MobileIcon name="bell" />)}
        </nav>
        <div role="status" className="toast">{toast}</div>
      </div>
    </section>
    {panel === 'guide' && <Sheet title="오늘, 공유함" close={close}>
      {intro}{guide}
      <small className="swipe-hint">오늘 화면에서 날짜 줄을 좌우로 밀면 주가 바뀌어요.</small>
      {tools}
    </Sheet>}
    {panel === 'qr' && <Sheet title="휴대폰으로 열기" close={close}>
      <p>카메라로 QR 코드를 스캔하세요. 휴대폰에서는 새 예시 데이터로 시작해요.</p>
      <QRCodeSVG value={location.origin + location.pathname} size={180} marginSize={3} title="모바일 체험 주소" />
    </Sheet>}
    {panel === 'reset' && <Sheet title="처음부터 체험할까요?" close={close}>
      <p>이 탭에서 추가한 일정, 메모와 집중 기록을 지우고 예시 데이터를 다시 불러와요.</p>
      <div className="actions">
        <button className="secondary" onClick={close}>취소</button>
        <button className="primary" onClick={() => {
          setData(sample(today)); setChoice(undefined); setEdited(undefined); go('오늘'); notify('예시 데이터로 돌아왔어요.');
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
    {panel === 'edit' && <Editor original={edited} date={page === '오늘' ? day : today} close={close}
      focus={edited?.date === today ? item => openFocus(item.id) : undefined}
      save={item => {
        const items = edited ? data.items.map(i => i.id === item.id ? item : i) : [item, ...data.items];
        setData({ ...data, items, added: data.added || !edited });
        go('오늘', item.date, item.id);
        notify(edited ? '변경 사항을 저장했어요.' : isTask(item) ? '할 일을 추가했어요.' : '약속을 추가했어요.');
      }}
      remove={item => {
        setData({ ...data, items: data.items.filter(i => i.id !== item.id) });
        close();
        notify('삭제했어요.');
      }} />}
    {panel === 'review' && <Review date={day} items={data.items.filter(i => i.date === day && isTask(i))}
      note={data.reviews[day] ?? ''} close={close} save={(note, moved) => {
        const next = shift(day, 1);
        setData({ ...data, reviews: { ...data.reviews, [day]: note },
          items: data.items.map(i => moved.includes(i.id) ? { ...i, date: next } : i) });
        if (moved.length) go('오늘', next, moved[0]);
        else close();
        notify(moved.length ? '선택한 일을 다음 날로 옮겼어요.' : '회고를 저장했어요.');
      }} />}
  </main>;
}

createRoot(document.getElementById('root')!).render(<DemoApp />);
