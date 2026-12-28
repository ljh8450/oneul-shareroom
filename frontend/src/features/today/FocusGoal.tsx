import { useEffect, useRef, useState } from 'react';
import { bookTime, taskTimes, type useBookChoice } from './FocusBooks';
import { validGoal, sumMinutes, targetMinutes, type Allocation, type useFocusGoal } from './useFocusGoal';
import { suggestFocus } from './focusEstimate';
import type { StudyMe } from '../study/types';
import './focusGoal.css';

type Props = {
  goal: ReturnType<typeof useFocusGoal>;
  choice: ReturnType<typeof useBookChoice>;
  me: StudyMe;
  elapsed: number;
  close: () => void;
};
type Row = { included: boolean; value: string; suggested?: boolean };
type Edits = Record<string, Row>;

function number(value: string) {
  return /^\d{1,4}$/.test(value) ? Number(value) : NaN;
}

export function FocusGoal(props: Props) {
  const [revision, reload] = useState({ n: 0, device: false });
  return <Editor key={revision.n} {...props} device={revision.device}
    reload={(device = false) => reload(prev => ({ n: prev.n + 1, device }))}/>;
}

function Editor({ goal, choice, me, elapsed, close, device, reload }: Props & {
  device: boolean; reload: (device?: boolean) => void;
}) {
  const [initial] = useState(() => device && goal.conflict ? {
    daily: goal.conflict.daily,
    allocations: Object.keys(goal.conflict.minutes).length ? goal.conflict.minutes : undefined,
  } : goal);
  const [version, setVersion] = useState(goal.version);
  const [error, setError] = useState('');
  const message = useRef<HTMLDivElement>(null);
  const [byTask, setByTask] = useState(!!initial.allocations);
  const [hours, setHours] = useState(String(Math.floor(initial.daily / 60)));
  const [minutes, setMinutes] = useState(String(initial.daily % 60));
  const [edits, setEdits] = useState<Edits>({});
  const [notice, setNotice] = useState('');
  const tasks = choice.tasks ?? [];
  const seconds = taskTimes(me, elapsed);
  const fingerprint = JSON.stringify(tasks.map(t => [t.id, t.version, t.title, t.completedAt]));
  const [editing, setEditing] = useState('');
  const stale = goal.version !== version || (byTask && !!editing && !!choice.tasks && editing !== fingerprint);
  useEffect(() => {
    if (stale || error) message.current?.scrollIntoView({ block: 'nearest' });
  }, [stale, error]);

  const rows = tasks.map(task => {
    const planned = initial.allocations?.[task.id];
    const row = edits[task.id] ?? {
      included: !!planned || (!initial.allocations && !task.completedAt),
      value: planned ? String(planned) : '',
    };
    return { ...row, task };
  });
  const selected = rows.filter(r => r.included);
  const missing = initial.allocations && Object.keys(initial.allocations)
    .some(id => !tasks.some(task => task.id === id));
  const blanks = selected.filter(r => !r.value && !r.task.completedAt);
  const assignments: Allocation = Object.fromEntries(selected.map(row => [row.task.id, number(row.value)]));
  const direct = number(hours) * 60 + number(minutes);
  const total = byTask ? sumMinutes(assignments) : direct;
  const invalid = byTask
    ? !selected.length || !Object.values(assignments).every(validGoal)
    : number(minutes) >= 60;
  const incomplete = byTask && selected.every(r => !r.value || validGoal(number(r.value))) && invalid;
  const ready = validGoal(total) && !invalid && !stale && version !== undefined && !goal.busy;
  const worked = me.week[6] + elapsed;
  const remaining = total * 60 - worked;

  function edit(id: string, row: Row) {
    setEditing(fingerprint);
    setEdits({ ...edits, [id]: row });
    setNotice('');
  }
  function suggest() {
    const ids = new Set(blanks.map(r => r.task.id));
    const next = { ...edits };
    try {
      const result = suggestFocus(tasks.filter(t => t.completedAt || ids.has(t.id)), seconds);
      for (const id of ids) {
        if (!validGoal(result[id])) throw new Error();
        next[id] = { included: true, value: String(result[id]), suggested: true };
      }
      setEditing(fingerprint);
      setEdits(next);
      setNotice('빈칸 ' + ids.size + '개에 제안했어요. 시간을 확인하고 조정하세요.');
    } catch {
      setNotice('예상 시간을 제안하지 못했어요. 직접 분을 입력해 주세요.');
    }
  }

  return <form data-no-ai="" onSubmit={async event => {
    event.preventDefault();
    if (!ready) return;
    const failure = await goal.apply({ daily: byTask ? (device ? initial.daily : goal.daily) : direct,
      minutes: byTask ? assignments : {} });
    if (!failure) close();
    else {
      setError(failure.message);
      if (byTask && failure.refreshTasks) choice.retry();
    }
  }}>
    <header inert={goal.busy}>
      <h2 id="focus-title">오늘의 집중 목표</h2>
      <div className="goal-switch" role="group" aria-label="목표 설정 방식">
        <button type="button" aria-pressed={!byTask} onClick={() => setByTask(false)}>직접 설정</button>
        <button type="button" aria-pressed={byTask} onClick={() => setByTask(true)}>
          할 일별 배분 <small aria-hidden="true">AI</small>
        </button>
      </div>
    </header>
    <div className="goal-body" inert={goal.busy}>
      {stale ? <div className="goal-message goal-review" role="alert" ref={message}>
        <strong>목표나 할 일이 바뀌었어요.</strong>
        <p>현재 계정 목표는 {bookTime(goal.target * 60)}예요. 다시 불러오면 편집 내용이 사라져요.</p>
        <div>
          <button type="button" className="team-secondary" onClick={() => reload()}>다시 불러오기</button>
          <button type="button" className="team-secondary" onClick={() => {
            setVersion(goal.version);
            setEditing(fingerprint);
            setError('');
          }}>내 입력 유지</button>
        </div>
      </div> : error || goal.importError || version === undefined ? <div className="goal-message goal-review" role="alert" ref={message}>
        {error || goal.importError || '계정 설정을 확인할 수 없어요. 새로고침해 주세요.'}
      </div> : goal.conflict && <div className="goal-message goal-review">
        <strong>{device ? '이 기기의 이전 설정을 확인하세요' : '계정과 이 기기의 이전 목표가 달라요'}</strong>
        <p>계정 {bookTime(goal.target * 60)} · 이 기기 {bookTime(targetMinutes(goal.conflict) * 60)}</p>
        {device ? <>
          <p>목표 적용을 누르면 이 설정이 모든 기기에 반영돼요. 기본 목표는 {bookTime(initial.daily * 60)}예요.</p>
          <button type="button" className="team-secondary" onClick={() => reload()}>계정 설정 보기</button>
        </> : <div>
          <button type="button" className="team-secondary" onClick={goal.resolveLegacy}>계정 목표 유지</button>
          <button type="button" className="team-secondary" onClick={() => reload(true)}>기기 설정 보기</button>
        </div>}
      </div>}
      {!byTask ? <>
        <div className="goal-duration">
          <label><input type="text" inputMode="numeric" autoComplete="off" aria-label="목표 시간"
            value={hours} onFocus={e => e.target.select()} onChange={e => setHours(e.target.value)}
            aria-invalid={!Number.isInteger(number(hours)) || number(hours) > 24}/>시간</label>
          <label><input type="text" inputMode="numeric" autoComplete="off" aria-label="목표 분"
            value={minutes} onFocus={e => e.target.select()} onChange={e => setMinutes(e.target.value)}
            aria-invalid={!Number.isInteger(number(minutes)) || number(minutes) > 59}/>분</label>
        </div>
        <div className="focus-presets">
          {[2,3,4,5].map(value => <button key={value} type="button" className="team-secondary"
            aria-pressed={ready && direct === value * 60} onClick={() => {
              setHours(String(value));
              setMinutes('0');
            }}>{value}시간</button>)}
        </div>
        <p>같은 계정의 모든 기기에서 매일 사용할 목표예요. {goal.allocations
          ? '적용하면 오늘의 할 일별 배분을 해제해요.' : '한 번에 집중할 시간은 타이머에서 따로 정해요.'}</p>
      </> : choice.failed ? <div className="goal-message" role="alert">
        오늘의 할 일을 불러오지 못했어요.
        <button type="button" className="team-secondary" onClick={choice.retry}>다시 시도</button>
      </div> : !choice.tasks ? <p role="status">할 일을 불러오고 있어요.</p>
        : !tasks.length ? <p>오늘 목록에 할 일을 추가하면 시간을 나눌 수 있어요. 지금은 직접 설정을 이용해 주세요.</p>
        : <>
          <section className="goal-assistant">
            <button type="button" onClick={suggest} disabled={!blanks.length}>
              <svg aria-hidden="true" width="20" height="20" viewBox="0 0 20 20" fill="currentColor">
                <path d="M8 2 Q9 10 16 11 Q9 12 8 20 Q7 12 0 11 Q7 10 8 2 M15 0 Q16 4 20 5 Q16 6 15 10 Q14 6 10 5 Q14 4 15 0"/>
              </svg>AI로 빈칸 채우기
            </button>
            <p>이 기기에서 제목과 오늘 완료한 기록을 비교해요. 비슷한 예시가 없으면 30분을 제안해요.</p>
            {notice && <span role="status">{notice}</span>}
          </section>
          {missing && <p>목록에서 빠진 할 일은 다시 적용할 때 제외돼요.</p>}
          <div className="goal-legend"><strong>오늘 할 일 {selected.length}개 선택</strong><span>예상 시간</span></div>
          <div className="goal-rows">
            {rows.map(({ task, value, included, suggested }) => {
              const actual = seconds[task.id];
              return <div className="goal-row" key={task.id}>
                <button type="button" aria-pressed={included} aria-label={task.title + ' 목표에 포함'}
                  onClick={() => edit(task.id, { value: value || (!included && task.completedAt && actual
                    ? String(Math.ceil(actual / 60)) : ''), included: !included, suggested })}>
                  <span aria-hidden="true">{included ? '✓' : '+'}</span>
                  <span>{task.title}<small>{task.completedAt && '완료 · '}{actual ? bookTime(actual) + ' 집중' : '시작 전'}</small></span>
                </button>
                {included ? <label>
                  {suggested && <small>AI</small>}
                  <input type="text" inputMode="numeric" autoComplete="off"
                    aria-label={task.title + ' 예상 분'} value={value} placeholder="—" onFocus={e => e.target.select()}
                    onChange={e => edit(task.id, { included, value: e.target.value })}
                    aria-invalid={!!value && !validGoal(number(value))}/>분
                </label> : <span>제외</span>}
              </div>;
            })}
          </div>
          <p>이미 집중한 시간을 포함해 입력해요. 자유 집중과 제외한 일의 기록도 오늘 누적에 포함돼요. 같은 계정의 모든 기기에 오늘만 적용돼요.</p>
        </>}
    </div>
    <footer>
      <div className="goal-total" aria-live="polite">
        <div><span>{byTask ? '하루 목표 합계' : '하루 목표'}</span>
          <strong>{validGoal(total) && !invalid ? bookTime(total * 60) : '—'}</strong></div>
        {ready ? <span>{remaining > 0 ? bookTime(remaining) + ' 남음' : '오늘 목표 달성 ✦'}</span>
          : stale || goal.busy || (byTask && !tasks.length) ? null : <span className={incomplete ? '' : 'team-error'}>
            {!byTask ? '1분~24시간, 분은 0~59로 입력하세요.'
              : !selected.length ? '할 일을 선택하세요.' : incomplete ? '빈칸에 시간을 입력하세요.'
              : invalid ? '일마다 1~1,440분을 입력하세요.' : '합계를 24시간 이내로 조정하세요.'}
          </span>}
      </div>
      <div className="team-actions">
        <button type="button" className="team-secondary" disabled={goal.busy} onClick={close}>취소</button>
        <button type="submit" className="team-primary" disabled={!ready}>{goal.busy ? '저장 중' : '목표 적용'}</button>
      </div>
    </footer>
  </form>;
}
