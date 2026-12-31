import { useEffect, useRef, useState, type ReactNode } from 'react';
import { MobileIcon } from '../MobileIcon';
import { isTask, label, shift, team, type Item } from './planner';

export function Sheet({ title, children, close }: { title: string; children: ReactNode; close: () => void }) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const panel = ref.current!;
    panel.showModal();
    return () => panel.close();
  }, []);
  return <dialog ref={ref} aria-labelledby="sheet-title" onCancel={close} onClick={e => {
    if (e.target === ref.current) close();
  }}>
    <div className="sheet">
      <header className="row">
        <h2 id="sheet-title">{title}</h2>
        <button className="icon close" aria-label="닫기" onClick={close}>×</button>
      </header>
      {children}
    </div>
  </dialog>;
}

type EditorProps = {
  original?: Item;
  event?: boolean;
  date: string;
  save: (item: Item) => void;
  remove: (item: Item) => void;
  focus?: (item: Item) => void;
  close: () => void;
};
export function Editor({ original, date, save, remove, focus, close, event }: EditorProps) {
  const [item, setItem] = useState<Item>(original ?? { id: '', kind: event ? 'event' : 'task', title: '', date, time: '14:00' });
  const [deleting, setDeleting] = useState(false);
  const [error, setError] = useState('');
  const prep = item.kind === 'prep';
  const task = isTask(item);
  const noun = prep ? '내 준비' : task ? '할 일' : '개인 약속';
  if (deleting && original) return <Sheet title={noun + ' 삭제'} close={close}>
    <p>‘{original.title}’ 항목을 체험 목록에서 삭제할까요?</p>
    <div className="actions">
      <button className="secondary" onClick={() => setDeleting(false)}>취소</button>
      <button className="primary danger" onClick={() => remove(original)}>삭제하기</button>
    </div>
  </Sheet>;
  return <Sheet title={original ? noun + ' 편집' : '새 계획 추가'} close={close}>
    <form onSubmit={event => {
      event.preventDefault();
      if (!item.title.trim()) return setError('제목을 입력해 주세요.');
      save({ ...item, id: item.id || 'item-' + Date.now(), title: item.title.trim(),
        note: item.note?.trim(), time: task ? undefined : item.time });
    }}>
      {!original && <div className="switch">
        <button type="button" aria-pressed={task} onClick={() => setItem({ ...item, kind: 'task' })}>할 일</button>
        <button type="button" aria-pressed={!task} onClick={() => setItem({ ...item, kind: 'event' })}>개인 약속</button>
      </div>}
      {prep ? <p><small>{team}</small><br /><b>{item.title}</b></p> :
        <label>제목<input required maxLength={80} value={item.title} placeholder={task ? '예) 발표 자료 검토하기' : '예) 친구와 점심 먹기'}
          onChange={e => { setError(''); setItem({ ...item, title: e.target.value }); }} /></label>}
      {error && <p role="alert">{error}</p>}
      <div className="fields">
        <label>날짜<input type="date" min="0001-01-01" max="9999-12-31" required value={item.date}
          onChange={e => setItem({ ...item, date: e.target.value })} /></label>
        {!task && <label>시작 시간<input type="time" required value={item.time}
          onChange={e => setItem({ ...item, time: e.target.value })} /></label>}
      </div>
      <label>개인 메모<textarea value={item.note ?? ''} maxLength={300} rows={2} placeholder="선택 사항"
        onChange={e => setItem({ ...item, note: e.target.value })} /></label>
      <div className="actions">
        {original && !prep && <button className="icon delete" aria-label="삭제" type="button" onClick={() => setDeleting(true)}>
          <MobileIcon name="trash" /></button>}
        <button className="secondary" type="button" onClick={close}>취소</button>
        <button className="primary">{original ? '저장하기' : noun + ' 추가'}</button>
      </div>
      {original && task && focus && <button type="button" className="text-link wide" onClick={() => focus(original)}
        disabled={item.title !== original.title || item.date !== original.date || item.note !== original.note}>
        이 일에 집중하기 <MobileIcon name="right" /></button>}
    </form>
  </Sheet>;
}

type ReviewProps = {
  date: string; items: Item[]; note: string;
  save: (note: string, moved: string[]) => void; close: () => void;
};
export function Review({ date, items, note, save, close }: ReviewProps) {
  const [text, setText] = useState(note);
  const [moved, setMoved] = useState<string[]>([]);
  const open = items.filter(item => item.kind === 'task' && !item.done);
  return <Sheet title="하루 회고" close={close}>
    <p>{label(date)} · {items.filter(item => item.done).length}개 완료</p>
    <label>오늘 어땠나요?<textarea maxLength={300} rows={3} placeholder="오늘 잘한 일 한 가지" value={text}
      onChange={e => setText(e.target.value)} /></label>
    {open.length > 0 && shift(date, 1) && <fieldset>
      <legend>다음 날로 넘길 개인 할 일</legend>
      <small>{label(shift(date, 1))}에 이어서 할 일을 골라 보세요.</small>
      {open.map(item => <label key={item.id} className="choice">
        <input type="checkbox" checked={moved.includes(item.id)} onChange={e => setMoved(e.target.checked
          ? [...moved, item.id] : moved.filter(id => id !== item.id))} />{item.title}
      </label>)}
    </fieldset>}
    <button className="primary wide" onClick={() => save(text.trim(), moved)}>
      {moved.length ? '회고 저장하고 ' + moved.length + '개 넘기기' : '회고 저장하기'}
    </button>
  </Sheet>;
}
