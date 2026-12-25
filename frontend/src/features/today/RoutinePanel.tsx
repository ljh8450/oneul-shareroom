import { useOpeningPanels } from './openingPanels';
import { ChoiceBar } from '../../shared/ui/ChoiceBar';
import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { ItemReminder, PersonalDeviceHint } from './ConnectedPlanner';
import { chooseDefault, createTemplate, getRoutineWithTemplates, prepareRoutine, updateRoutine, updateRoutineReminder } from './routineApi';
import type { RoutineEntry, RoutineItem, RoutineTemplate } from './routineApi';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { useTeamAction, useTeamQuery } from '../../shared/api/useTeamRequests';

const blank: RoutineItem = { id: null, title: '', repeat: 'DAILY', startsLocalTime: null, quantity: null };
const examples: RoutineItem[] = [{ ...blank, title: '영어 읽기', quantity: '10쪽' },
  { ...blank, title: '하루 계획 정리', repeat: 'WEEKDAYS', quantity: '5분' }];

type RoutineChanges = Partial<Pick<RoutineEntry, 'status' | 'position' | 'quantity' | 'progressMemo'>>;
type DraftField = { text: string; basis: string | null };
type TemplateSource = 'draft' | 'example';

function draftAfterSave(current: DraftField | null, submitted: DraftField | null, saved: string | null) {
  if (!submitted || !current) return current;
  return current === submitted ? null : { ...current, basis: saved };
}

export type RoutinePreview = {
  date: string; accountId: string; failed: boolean;
  pending: Pick<RoutineEntry, 'id' | 'title' | 'startsLocalTime'>[];
  showAll: () => void;
};

type RoutineProps = {
  date: string; editable: boolean; accountId: string; checkSession: () => void; onChange: () => void; dataRevision: number;
  onPreview?: (preview: RoutinePreview | null) => void;
};

export function RoutinePanel(props: RoutineProps) {
  // A background reload keeps drafts. A different owner or day cannot inherit them.
  return <RoutineView key={props.accountId + '/' + props.date} {...props} />;
}

function RoutineView({ date, editable, accountId, checkSession, onChange, dataRevision, onPreview }: RoutineProps) {
  const panel = useOpeningPanels();
  const read = useCallback(async (signal: AbortSignal) => {
    const { templates, day: current } = await getRoutineWithTemplates(date, accountId, signal, panel);
    if (signal.aborted) throw new DOMException('Cancelled', 'AbortError');
    const day = editable && current.templateId === null && templates.some(template => template.isDefault)
      ? await prepareRoutine(accountId, date, null, signal) : current;
    return { templates, day };
  }, [accountId, date, editable, panel]);
  const query = useTeamQuery(read, true, checkSession, true, dataRevision);
  const action = useTeamAction(checkSession);
  const [filter, setFilter] = useState<'ALL' | RoutineEntry['status']>('ALL');
  const [creating, setCreating] = useState(false);
  const [title, setTitle] = useState('');
  const [items, setItems] = useState([blank]);
  const [notice, setNotice] = useState('');
  const pending = useRef<Partial<Record<TemplateSource, { body: string; key: string }>>>({});
  const data = query.result.kind === 'ready' ? query.result.data : null;
  const error = query.result.kind === 'error' ? query.result.error : query.result.kind === 'ready' ? query.result.refreshFailure?.error : null;
  const disabled = query.checking || action.busy || !!error;

  // Publish the same day's committed rows. A second read would race routine edits and default selection.
  const rows = data?.day.entries;
  useLayoutEffect(() => {
    if (!onPreview || query.checking || (!rows && !error)) return;
    const pending = error ? [] : (rows ?? []).filter(entry => entry.status === 'PENDING')
      .map(({ id, title, startsLocalTime }) => ({ id, title, startsLocalTime }));
    onPreview({ accountId, date, pending, failed: !!error, showAll: () => setFilter('ALL') });
    return () => onPreview(null);
  }, [onPreview, accountId, date, query.checking, error, rows]);

  const entries = data?.day.entries ?? [];
  const count = (status: RoutineEntry['status']) => entries.filter(entry => entry.status === status).length;
  const filtered = filter !== 'ALL';

  function makeTemplate(source: TemplateSource) {
    if (disabled) return;
    const name = source === 'example' ? '기본 생활 루틴' : title.trim();
    const entries = source === 'example' ? examples : items.map(item => ({
      ...item, title: item.title.trim(), quantity: item.quantity?.trim() || null,
    }));
    // Adding a sample must not discard the user's draft or its retry key.
    const body = JSON.stringify({ name, entries });
    const prior = pending.current[source];
    const key = prior?.body === body ? prior.key : crypto.randomUUID();
    pending.current[source] = { body, key };
    setNotice('');
    void action.run(async signal => {
      const saved = await createTemplate(accountId, name, entries, key, signal);
      if (signal.aborted) return;
      if (source === 'draft') {
        setCreating(false);
        setTitle('');
        setItems([blank]);
      }
      delete pending.current[source];
      setNotice(`‘${saved.title}’을 저장했어요. 기본 루틴이나 오늘 루틴으로 선택할 수 있어요.`);
      query.reload();
    });
  }

  function patch(entry: RoutineEntry, changes: RoutineChanges, onSaved?: (saved: RoutineEntry) => void) {
    void action.run(async signal => {
      try {
        const saved = await updateRoutine(accountId, date, entry, changes, signal);
        if (signal.aborted) return;
        if (changes.position === undefined) query.update(previous => ({ ...previous, day: { ...previous.day,
          entries: previous.day.entries.map(item => item.id === saved.id ? saved : item) } }));
        else query.reload();
        onSaved?.(saved);
        if (changes.status !== undefined) onChange();
        setNotice('오늘 루틴을 저장했어요.');
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError && [404, 409].includes(error.status)) query.reload();
        throw error;
      }
    });
  }

  function saveReminder(template: RoutineTemplate, item: RoutineItem) {
    setNotice('');
    void action.run(async signal => {
      try {
        await updateRoutineReminder(accountId, template, item, signal);
        if (signal.aborted) return;
        setNotice(item.title + (item.remindAtStart ? ' · 시작 알림을 저장했어요.' : ' · 시작 알림을 껐어요.'));
        query.reload();
      } catch (error) {
        if (!signal.aborted && error instanceof TeamApiError && [404, 409].includes(error.status)) query.reload();
        throw error;
      }
    });
  }

  return <section className="team-card planner-section" aria-labelledby="routine-heading">
    <div className="today-task-heading">
      <h2 id="routine-heading" tabIndex={-1}>반복 루틴</h2>
      {editable && entries.length > 0 && !error && <button type="button" className="team-text-button" onClick={() => {
        const settings = document.getElementById('routine-settings');
        settings?.focus({ preventScroll: true });
        settings?.scrollIntoView({ block: 'start' });
      }}>루틴 설정 ↓</button>}
    </div>
    {!data && !error && <p role="status">루틴을 불러오고 있어요.</p>}
    {error != null && <div><p className="team-error" role="alert">루틴을 불러오지 못했어요.</p>
      <button className="team-secondary" type="button" onClick={query.reload}>루틴 다시 불러오기</button></div>}
    {data && !error && <>
      {entries.length === 1 && <p className="routine-total">
        {count('DONE')} / {entries.length} 완료
        <span>남은 루틴 {count('PENDING')}개</span>
      </p>}
      {(entries.length > 1 || filtered) && <ChoiceBar label="루틴 상태" value={filter} onChoose={value => setFilter(value)}
        options={[
          { id: 'ALL', label: '전체', count: entries.length },
          { id: 'PENDING', label: '남은 일', count: count('PENDING') },
          { id: 'DONE', label: '완료', count: count('DONE') },
          { id: 'SKIPPED', label: '건너뜀', count: count('SKIPPED') },
        ]} />}
      {filtered && !count(filter) && <div role="status">
        이 상태의 루틴이 없어요. <button type="button" className="team-text-button" onClick={() => setFilter('ALL')}>전체 보기</button>
      </div>}
      {entries.length ? <ul className="team-rows planner-routine-items" aria-label="날짜별 루틴">
        {entries.map(entry => <RoutineRow key={entry.id} entry={entry} editable={editable} disabled={disabled}
          filter={filter} save={patch} />)}
      </ul> : <p>{data.day.templateId ? '이 날짜에 반복하는 항목이 없어요.' : '이 날짜에 준비된 루틴이 없어요.'}</p>}
      {editable && <div className="routine-settings" id="routine-settings" tabIndex={-1}>
        {data.templates.length > 0 && <p className="team-meta" id="routine-choice-hint">
          기본 루틴은 반복일마다 적용돼요. 오늘 루틴을 바꿔도 기본 설정은 그대로예요.
        </p>}
        {data.templates.length > 0 && <div className="planner-settings-grid">
          <div className="planner-field"><label htmlFor="routine-default">기본 루틴</label>
          <select id="routine-default" aria-describedby="routine-choice-hint"
            value={data.templates.find(template => template.isDefault)?.id ?? ''} disabled={disabled}
            onChange={event => {
              const id = event.target.value || null;
              void action.run(async signal => {
                await chooseDefault(accountId, id, signal);
                if (!signal.aborted) { setNotice('기본 루틴을 저장했어요.'); query.reload(); }
              });
            }}><option value="">기본 루틴 없음</option>{data.templates.map(template =>
              <option value={template.id} key={template.id}>{template.title}</option>)}</select></div>
          <div className="planner-field"><label htmlFor="routine-today">오늘 루틴</label>
          <select id="routine-today" aria-describedby="routine-choice-hint" value={data.day.templateId ?? ''} disabled={disabled}
            onChange={event => {
              const id = event.target.value;
              if (!id) return;
              void action.run(async signal => {
                const day = await prepareRoutine(accountId, date, id, signal);
                if (!signal.aborted) {
                  query.update(previous => ({ ...previous, day }));
                  setFilter('ALL');
                  onChange();
                  setNotice('오늘 루틴을 바꿨어요.');
                }
              });
            }}><option value="" disabled>오늘 루틴 선택</option>{data.templates.map(template =>
              <option value={template.id} key={template.id}>{template.title}</option>)}</select></div>
        </div>}
        {data.templates.filter(t => t.isDefault || t.id === data.day.templateId).map(template =>
          <details key={template.id} className="routine-alarms" onChange={() => setNotice('')}>
            <summary>{template.isDefault ? '기본' : '오늘'} 루틴 시작 알림 · {template.items.filter(i => i.remindAtStart).length}개</summary>
            <p className="team-meta">{template.title} · {template.isDefault
              ? '앱을 열지 않아도 반복일마다 시작 알림을 예약해요.'
              : '오늘과 이 루틴을 다시 선택한 날에 적용돼요.'} 저장하면 오늘 남은 해당 항목의 알림도 바뀌어요.</p>
            <PersonalDeviceHint />
            {template.items.map(item => <RoutineReminderEditor key={item.id + ':' + item.startsLocalTime + ':' + !!item.remindAtStart}
              item={item} disabled={disabled} save={updated => saveReminder(template, updated)} />)}
          </details>)}
        <div className="team-actions">
          <button className="team-secondary" disabled={disabled} type="button" onClick={() => setCreating(!creating)}>
            {creating ? '작성 닫기' : '루틴 만들기'}
          </button>
          <button className="team-secondary" disabled={disabled} type="button" onClick={() => makeTemplate('example')}>
            예시 루틴 추가
          </button>
        </div>
        {creating && <form className="planner-form" aria-label="루틴 만들기" onSubmit={event => {
          event.preventDefault();
          makeTemplate('draft');
        }}>
          <label>루틴 이름<input value={title} disabled={action.busy} required maxLength={120} onChange={event => setTitle(event.target.value)} /></label>
          {items.map((item, index) => <fieldset key={index} className="planner-fields" disabled={action.busy}>
            <legend>루틴 항목 {index + 1}</legend>
            <label>항목 이름<input required maxLength={120} value={item.title} onChange={event => setItems(previous =>
              previous.map((current, position) => position === index ? { ...current, title: event.target.value } : current))} /></label>
            <div className="planner-settings-grid">
              <div className="planner-field"><label htmlFor={'routine-repeat-' + index}>반복</label>
              <select id={'routine-repeat-' + index} value={item.repeat} onChange={event => setItems(previous => previous.map((current, position) =>
                position === index ? { ...current, repeat: event.target.value as RoutineItem['repeat'] } : current))}>
                <option value="DAILY">매일</option><option value="WEEKDAYS">평일</option>
              </select></div>
              <label>기본 분량<input maxLength={160} value={item.quantity ?? ''} onChange={event => setItems(previous =>
                previous.map((current, position) => position === index ? { ...current, quantity: event.target.value } : current))} /></label>
            </div>
            <RoutineAlarmInputs item={item} onChange={updated => setItems(previous =>
              previous.map((current, position) => position === index ? updated : current))} />
            {items.length > 1 && <button className="team-text-button team-danger-text" type="button"
              onClick={() => setItems(previous => previous.filter((_, position) => position !== index))}>항목 삭제</button>}
          </fieldset>)}
          {items.some(item => item.remindAtStart) && <>
            <small>저장한 뒤 기본 루틴으로 선택하면 반복일에 맞춰 시작 알림을 받아요.</small>
            <PersonalDeviceHint link={false} />
          </>}
          <div className="team-actions">
            <button className="team-secondary" type="button" disabled={items.length >= 40 || disabled}
              onClick={() => setItems(previous => [...previous, blank])}>루틴 항목 추가</button>
            <button className="team-primary" disabled={disabled || !title.trim() || items.some(item => !item.title.trim())}>루틴 저장</button>
          </div>
        </form>}
      </div>}
    </>}
    {action.error != null && <p className="team-error" role="alert">{action.error instanceof TeamApiError && action.error.status === 409
      ? '다른 화면에서 루틴이 바뀌었어요. 최신 항목을 확인해 주세요.' : teamErrorMessage(action.error)}</p>}
    {notice && <p role="status">{notice}</p>}
  </section>;
}

function RoutineAlarmInputs({ item, onChange }: { item: RoutineItem; onChange: (item: RoutineItem) => void }) {
  const timeId = useId();
  return <div className="routine-alarm-inputs" data-field-assist-group>
    <div className="alarm-time-heading"><label htmlFor={timeId}>시작 시각 (서울)</label><span data-field-assist-slot /></div>
    <input id={timeId} type="time" value={item.startsLocalTime ?? ''} placeholder="09:00"
      pattern="([01][0-9]|2[0-3]):[0-5][0-9]" onChange={e => onChange({ ...item,
        startsLocalTime: e.target.value || null, remindAtStart: !!e.target.value && !!item.remindAtStart })}/>
    <label className="today-check"><input type="checkbox" disabled={!item.startsLocalTime}
      checked={!!item.remindAtStart} onChange={e => onChange({ ...item, remindAtStart: e.target.checked })}/>
      시작할 때 알림</label>
  </div>;
}

function RoutineReminderEditor({ item, disabled, save }: {
  item: RoutineItem; disabled: boolean; save: (item: RoutineItem) => void;
}) {
  const [draft, setDraft] = useState(item);
  const changed = draft.startsLocalTime !== item.startsLocalTime || !!draft.remindAtStart !== !!item.remindAtStart;
  return <form className="planner-form" aria-label={item.title + ' 시작 알림'} onSubmit={event => {
    event.preventDefault();
    if (!disabled && changed) save(draft);
  }}>
    <fieldset className="planner-fields" disabled={disabled}>
      <legend>{item.title} · {item.repeat === 'DAILY' ? '매일' : '평일'}</legend>
      <RoutineAlarmInputs item={draft} onChange={setDraft} />
      {changed && <button className="team-secondary" type="submit">시각과 알림 저장</button>}
    </fieldset>
  </form>;
}

function RoutineRow({ entry, editable, disabled, save, filter }: {
  filter: 'ALL' | RoutineEntry['status'];
  entry: RoutineEntry; editable: boolean; disabled: boolean;
  save: (entry: RoutineEntry, changes: RoutineChanges, onSaved?: (saved: RoutineEntry) => void) => void;
}) {
  const [editing, setEditing] = useState(false);
  const editButton = useRef<HTMLButtonElement>(null);
  const revision = useRef(0);
  function closeEditor() {
    setEditing(false);
    setQuantity(null);
    setMemo(null);
    requestAnimationFrame(() => editButton.current?.focus({ preventScroll: true }));
  }
  const [quantity, setQuantity] = useState<DraftField | null>(null);
  const [memo, setMemo] = useState<DraftField | null>(null);
  const currentQuantity = quantity?.text ?? entry.quantity ?? '';
  const currentMemo = memo?.text ?? entry.progressMemo ?? '';
  const nextQuantity = currentQuantity.trim() || null;
  const nextMemo = currentMemo || null;
  const changedQuantity = quantity !== null && nextQuantity !== entry.quantity;
  const changedMemo = memo !== null && nextMemo !== entry.progressMemo;
  const quantityConflict = changedQuantity && quantity.basis !== entry.quantity;
  const memoConflict = changedMemo && memo.basis !== entry.progressMemo;
  const conflict = quantityConflict || memoConflict;
  const row = useRef<HTMLLIElement>(null);
  useEffect(() => {
    if (location.hash.endsWith('-routine-' + entry.id)) row.current?.focus();
  }, [entry.id]);
  return <li id={'routine-' + entry.id} hidden={filter !== 'ALL' && filter !== entry.status} className="planner-routine-row" tabIndex={-1} ref={row} data-status={entry.status}>
    <div className="today-task-heading"><strong>{entry.title}</strong>
      <span className="team-role">{entry.status === 'DONE' ? '완료' : entry.status === 'SKIPPED' ? '건너뜀' : '미완료'}</span>
    </div>
    <div className="routine-summary">
      {entry.startsLocalTime && <time dateTime={entry.startsLocalTime}>{entry.startsLocalTime.slice(0, 5)}</time>}
      {entry.quantity && <span>{entry.quantity}</span>}
      {editable && entry.startsLocalTime && entry.status === 'PENDING' &&
        <ItemReminder key={entry.version} kind="ROUTINE_ENTRY" id={entry.id} />}
    </div>
    {!editing && entry.progressMemo && <p className="planner-memo">{entry.progressMemo}</p>}
    {entry.recentMemo && (editing || entry.recentMemo !== entry.progressMemo) && <p className="team-meta planner-memo">이전 기록 · {entry.recentDate} · {entry.recentMemo}</p>}
    {editable && <>
      <div className="team-actions routine-actions">
        <button className="team-secondary" type="button" disabled={disabled} aria-label={entry.title + ' 완료 전환'}
          onClick={() => save(entry, { status: entry.status === 'DONE' ? 'PENDING' : 'DONE' })}>{entry.status === 'DONE' ? '완료 해제' : '완료'}</button>
        <button className="team-text-button" type="button" disabled={disabled} aria-label={entry.title + ' 건너뛰기 전환'}
          onClick={() => save(entry, { status: entry.status === 'SKIPPED' ? 'PENDING' : 'SKIPPED' })}>
          {entry.status === 'SKIPPED' ? '다시 진행' : '건너뛰기'}</button>
        {!editing && <button type="button" ref={editButton} className="team-text-button"
          onClick={() => setEditing(true)}>기록 편집</button>}
        <button hidden={filter !== 'ALL'} className="team-text-button" type="button" aria-label={entry.title + ' 위로 이동'} disabled={disabled || entry.position === 0}
          onClick={() => save(entry, { position: entry.position - 1 })}>위로</button>
      </div>
      {editing && <form className="planner-form" onSubmit={event => {
        event.preventDefault();
        if (disabled || conflict || (!changedQuantity && !changedMemo)) return;
        const submitted = revision.current;
        save(entry, { ...(changedQuantity ? { quantity: nextQuantity } : {}), ...(changedMemo ? { progressMemo: nextMemo } : {}) }, saved => {
          if (submitted === revision.current) {
            closeEditor();
            return;
          }
          setQuantity(current => draftAfterSave(current, changedQuantity ? quantity : null, saved.quantity));
          setMemo(current => draftAfterSave(current, changedMemo ? memo : null, saved.progressMemo));
        });
      }}>
        <label htmlFor={entry.id + '-quantity'}>오늘 분량</label>
        <input autoFocus id={entry.id + '-quantity'} maxLength={160} value={currentQuantity} onChange={event => {
          revision.current++;
          const text = event.target.value;
          setQuantity(previous => ({ text, basis: previous ? previous.basis : entry.quantity }));
        }} />
        <label htmlFor={entry.id + '-progress'}>오늘 진행 메모</label>
        <textarea id={entry.id + '-progress'} rows={2} maxLength={1000} value={currentMemo} onChange={event => {
          revision.current++;
          const text = event.target.value;
          setMemo(previous => ({ text, basis: previous ? previous.basis : entry.progressMemo }));
        }} />
        {conflict && <div className="today-conflict">
          <p role="alert">다른 화면에서 진행 기록이 바뀌었어요.</p>
          {quantityConflict && <p>저장된 분량 <strong>{entry.quantity || '없음'}</strong></p>}
          {memoConflict && <p>저장된 메모 <strong>{entry.progressMemo || '없음'}</strong></p>}
          <div className="team-actions">
            <button type="button" className="team-secondary" disabled={disabled} onClick={() => {
              if (quantityConflict) setQuantity(null);
              if (memoConflict) setMemo(null);
            }}>최신 진행값 사용</button>
            <button type="button" className="team-secondary" disabled={disabled} onClick={() => {
              if (quantityConflict) setQuantity({ ...quantity, basis: entry.quantity });
              if (memoConflict) setMemo({ ...memo, basis: entry.progressMemo });
            }}>내 입력으로 계속 편집</button>
          </div>
        </div>}
        <div className="team-actions">
          <button className="team-primary" disabled={disabled || conflict || (!changedQuantity && !changedMemo)}>진행 저장</button>
          <button type="button" className="team-secondary" disabled={disabled} onClick={closeEditor}>취소</button>
        </div>
      </form>}
    </>}
  </li>;
}
