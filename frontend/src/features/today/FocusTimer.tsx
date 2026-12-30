import { useEffect, useEffectEvent, useRef, useState, type ReactNode } from 'react';
import { maxMinutes, useFocus, validMinutes } from './useFocus';
import { BookStack, bookTime, TaskChoices, useBookChoice, type Tasks } from './FocusBooks';
import { useFocusGoal } from './useFocusGoal';
import { FocusGoal } from './FocusGoal';
import reader from './reader.svg';
import './focus.css';

const playIcon = <svg aria-hidden="true" width="15" height="15" viewBox="0 0 24 24">
  <path d="M6 4.6q0-1.5 1.5-.7l12 7.4q1.2.7 0 1.4l-12 7.4q-1.5.8-1.5-.7z" fill="currentColor"/>
</svg>;
const downIcon = <svg width="17" height="17" viewBox="0 0 24 24" aria-hidden="true">
  <path d="m6 9 6 6 6-6" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" fill="none"/>
</svg>;

type FocusProps = Parameters<typeof useFocus>[0] & {
  today?: Tasks;
  compact?: boolean;
  artwork?: ReactNode;
  studying?: string;
  sharingControl?: ReactNode;
  startSignal?: number;
  onMinutesChange?: (minutes: number) => void;
  onActiveChange?: (active: boolean) => void;
};

export function FocusTimer(props: FocusProps) {
  const { study, artwork, sharingControl, startSignal = 0, onMinutesChange, onActiveChange } = props;
  const timer = useFocus(props);
  const { minutes, seconds, clock, pending, busy, finished } = timer;
  const [draft, setDraft] = useState('');
  const [expanded, setExpanded] = useState(false);
  const [dialog, setDialog] = useState<'settings' | 'stop' | 'goal' | 'tasks' | null>(null);
  const box = useRef<HTMLDialogElement>(null);
  const compact = props.compact && !study;
  const folded = compact && !expanded;
  const active = !!clock;
  const running = !!clock?.end;
  const me = timer.snapshot;
  const goal = useFocusGoal({ accountId: props.accountId, checkSession: props.checkSession,
    snapshot: me, refresh: timer.refresh, acceptGoal: timer.acceptGoal });
  const total = me && me.week[6] + timer.elapsed;
  function editGoal() {
    if (goal.busy) return;
    setDialog('goal');
    // Revalidate the displayed version when a device has stayed on this page.
    void timer.refresh();
  }
  const choice = useBookChoice(props.accountId, me, props.today, dialog === 'tasks' || dialog === 'goal', active);
  const start = () => timer.start(choice.id);
  const link = active
    ? <span className="book-linked">{choice.id ? (choice.title ?? '연결한 할 일') + (running ? ' · 기록 중' : ' · 일시정지') : '자유 집중'}</span>
    : <button className="book-choice" type="button" data-connected={!!choice.id || undefined} disabled={busy || !!pending || !me} aria-haspopup="dialog"
        onClick={() => setDialog('tasks')}>
        <span>{choice.id ? choice.title ?? '연결한 할 일 확인' : '오늘 할 일 연결'}</span>
        <span aria-hidden="true">›</span>
      </button>;
  const disabled = busy || !!pending || !timer.ready;
  const selected = clock?.minutes ?? minutes;
  const signal = useRef(startSignal);
  const startFromProfile = useEffectEvent(start);
  useEffect(() => {
    if (signal.current !== startSignal) {
      signal.current = startSignal;
      startFromProfile();
    }
  }, [startSignal]);
  useEffect(() => { onMinutesChange?.(selected); }, [selected, onMinutesChange]);
  useEffect(() => { onActiveChange?.(active || disabled); }, [active, disabled, onActiveChange]);
  useEffect(() => {
    if (dialog) box.current?.showModal();
  }, [dialog]);
  const clockChanged = useEffectEvent(() => {
    if (dialog !== 'goal') box.current?.close();
  });
  useEffect(() => { clockChanged(); }, [clock?.id]);
  useEffect(() => { box.current?.close(); }, [me?.date]);

  function edit() {
    setDraft(String(minutes));
    setDialog('settings');
  }
  const countdown = <time role="timer" dateTime={'PT' + seconds + 'S'}>
    {String(Math.floor(seconds / 60)).padStart(2, '0')}:{String(seconds % 60).padStart(2, '0')}
  </time>;
  const controls = clock ? <>
    {clock.id && <button type="button" className={study ? 'team-primary' : 'team-secondary'} disabled={disabled}
      onClick={() => timer.transition(running ? 'PAUSE' : 'RESUME')}>{running ? '일시정지' : '계속하기'}</button>}
    <button type="button" className={study ? 'team-secondary' : 'team-text-button'} disabled={disabled}
      onClick={() => setDialog('stop')}>{study ? '종료' : '집중 중지'}</button>
  </> : study ? <>
    <button type="button" className="team-primary" onClick={start} disabled={disabled}>
      {playIcon}{minutes}분 시작
    </button>
    <button type="button" className="team-primary" aria-label="집중 시간 설정" onClick={edit} disabled={disabled}>
      {downIcon}
    </button>
  </> : <>
    <button type="button" className="team-text-button" onClick={edit} disabled={disabled}>시간 설정</button>
    <button type="button" className="team-secondary" onClick={start} disabled={disabled}>집중 시작</button>
  </>;

  return <section ref={timer.section} className={study ? 'study-focus' : 'team-card planner-focus book-focus'}
    data-compact={compact || undefined} data-folded={folded || undefined}
    aria-label="집중 타이머" aria-busy={busy || (!timer.ready && !timer.readFailed)} data-running={running} data-active={active}>
    {study ? <>
      <div className="study-focus-heading">
        <h2>{active ? running ? '집중 중' : '잠시 쉬는 중' : props.studying ?? '오늘 내 공부'}</h2>
        <span className="study-focus-share">{sharingControl}</span>
      </div>
      <div className="study-focus-body">
        <div>
          <div className="study-focus-total">
            {active ? <>{countdown}<small>남음</small></> : bookTime(me?.week[6] ?? study.week[6])}
          </div>
          <span className="focus-controls">{controls}</span>
        </div>
        <div className="study-focus-art" aria-hidden="true">{artwork}</div>
      </div>
      {me && <button type="button" className="study-goal" onClick={editGoal} disabled={goal.busy} aria-haspopup="dialog">
        <span>오늘 목표 {bookTime(goal.target * 60)}</span>
        <span>{me.week[6] + timer.elapsed >= goal.target * 60 ? '달성 ✦' :
          bookTime(goal.target * 60 - me.week[6] - timer.elapsed) + ' 남음'} ﹀</span>
      </button>}
      {link}
    </> : <>
      {compact && <header className="focus-overview">
        {folded && <>
          <div className="focus-overview-total">
            {total === undefined
              ? <strong>{timer.readFailed ? '집중 기록 확인 필요' : '집중 기록 확인 중'}</strong>
              : <>
                <strong>{props.today && props.today.date !== me?.date && '오늘 '}집중 {bookTime(total)}</strong>
                <small>목표 {bookTime(goal.target * 60)}{total >= goal.target * 60 && ' 달성 ✦'}</small>
                <progress aria-label="오늘 집중 목표" max={goal.target * 60} value={Math.min(total, goal.target * 60)} />
              </>}
          </div>
          <img src={reader} alt="" />
          {active ? <div className="focus-overview-time">
            {running ? '집중 중' : '일시정지'} {countdown}
          </div> : <button type="button" className="focus-start" aria-label="집중 시작"
              aria-description={minutes + '분'} disabled={disabled} onClick={start}>
            {playIcon}{minutes}분 시작
          </button>}
        </>}
        {link}
        <button type="button" className="focus-expand" aria-expanded={expanded} onClick={() => setExpanded(!expanded)}>
          <span>집중 설정</span> {downIcon}
        </button>
        {folded && active && <span className="focus-controls">{controls}</span>}
      </header>}
      {!folded && me && <BookStack key={me.date} me={me} elapsed={timer.elapsed} tasks={choice.tasks}
        selectedId={choice.id} goal={goal.target} change={editGoal} busy={goal.busy}/>}
      {!folded && <footer className="book-timer">
        {!compact && link}
        <div>
          <h2>{active && !running ? '잠시 쉬는 중' : selected + '분 집중'}</h2>
          {countdown}
        </div>
        <span className="focus-controls">{controls}</span>
        {timer.focusSeconds !== null && <small>전체 누적 {bookTime(timer.focusSeconds)} · 나만 보기</small>}
      </footer>}
    </>}
    {goal.busy && dialog !== 'goal' && <p role="status">계정에 목표를 저장하고 있어요.</p>}
    {me && !goal.busy && (goal.conflict || goal.importError) && <div className="goal-recovery" role="status">
      <span>{goal.conflict ? '이 기기의 이전 목표가 계정과 달라요.' : '이전 목표를 계정에 저장하지 못했어요.'}</span>
      <button type="button" className="team-secondary" onClick={editGoal}>목표 확인</button>
    </div>}
    {clock?.id === null && <p role="status">이전 타이머는 이 기기에서만 이어져요. 다음 집중부터 기록해요.</p>}
    {finished && <p role="status">집중 시간이 끝났어요.</p>}
    {timer.notice && <p role="status">{timer.notice}</p>}
    {(pending || timer.readFailed) && <p className="focus-retry" role="alert">
      {pending ? '저장 대기 · 요청 결과를 확인해 주세요.' : '최신 타이머를 확인하지 못했어요.'}
      <button type="button" className="team-secondary" onClick={timer.retry} disabled={busy}>다시 시도</button>
    </p>}
    {dialog && <dialog ref={box} onClose={() => setDialog(null)}
      onCancel={event => { if (dialog === 'goal' && goal.busy) event.preventDefault(); }}
      className={'team-dialog focus-settings' + (dialog === 'goal' ? ' goal-dialog' : '')} aria-labelledby="focus-title">
      {dialog === 'tasks' && me ? <TaskChoices me={me} selection={choice} allocations={goal.allocations} close={() => box.current?.close()}/>
        : dialog === 'goal' && me ? <FocusGoal me={me} choice={choice} goal={goal} elapsed={timer.elapsed} close={() => box.current?.close()}/>
        : dialog === 'settings' ? <form onSubmit={event => {
        event.preventDefault();
        const value = Number(draft);
        if (active || !validMinutes(value)) return;
        timer.configure(value);
        box.current?.close();
      }}>
        <h2 id="focus-title">집중 시간 설정</h2>
        <div className="focus-presets">
          {[15, 25, 45, 60].map(value => <button key={value} type="button" className="team-secondary"
            aria-pressed={Number(draft) === value} onClick={() => setDraft(String(value))}>{value}분</button>)}
        </div>
        <label htmlFor="focus-minutes">직접 입력 (1~180분)</label>
        <div className="focus-step">
        <button className="team-secondary" type="button" aria-label="1분 줄이기"
          disabled={!validMinutes(Number(draft)) || Number(draft) <= 1}
          onClick={() => setDraft(String(Number(draft) - 1))}>−</button>
        <input id="focus-minutes" type="number" inputMode="numeric" min={1} max={maxMinutes} step={1}
          required onFocus={event => event.target.select()} value={draft} aria-invalid={!validMinutes(Number(draft))} onChange={event => setDraft(event.target.value)} />
        <button className="team-secondary" type="button" aria-label="1분 늘리기"
          disabled={!validMinutes(Number(draft)) || Number(draft) >= maxMinutes}
          onClick={() => setDraft(String(Number(draft) + 1))}>+</button>
        </div>
        {!validMinutes(Number(draft)) && <p role="status">1부터 180까지 정수로 입력해 주세요.</p>}
        <div className="team-actions">
          <button type="button" className="team-secondary" onClick={() => box.current?.close()}>취소</button>
          <button className="team-primary" disabled={!validMinutes(Number(draft))}>적용</button>
        </div>
      </form> : <>
        <h2 id="focus-title">집중을 마칠까요?</h2>
        <p>{clock?.id ? '지금까지 집중한 시간만 기록해요. 쉬는 시간은 제외돼요.' : '이전 타이머는 공부 기록에 포함되지 않아요.'}</p>
        <div className="team-actions">
          <button type="button" className="team-secondary" onClick={() => box.current?.close()}>취소</button>
          <button type="button" className="team-primary" disabled={!active || disabled} onClick={() => {
            box.current?.close();
            timer.transition('STOP');
          }}>{clock?.id ? '기록하고 종료' : '타이머 종료'}</button>
        </div>
      </>}
    </dialog>}
  </section>;
}
