export type PreparationReuse = {
  source: string;
  titles: string[];
  picked: string[];
  onPick: (titles: string[]) => void;
};

export function PreparationPicker({ source, titles, picked, onPick, remaining, drafted, onAdd }: PreparationReuse & {
  remaining: number; drafted: Set<string>; onAdd: (titles: string[]) => void;
}) {
  const selected = titles.filter(title => picked.includes(title));
  const missing = selected.length !== picked.length;
  const duplicate = selected.some(title => drafted.has(title));
  const full = picked.length >= remaining;
  return <div className="preparation-picker">
    <div className="preparation-picker-heading">
      <svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2"
        strokeLinejoin="round" strokeLinecap="round">
        <path d="M3 4v6h6M3.2 10a9 9 0 1 1 2.2 8M12 7v5l3 2" />
      </svg>
      {source}에서 가져오기
      <small aria-live="polite">{selected.length}개 선택</small>
    </div>
    {titles.length > 0 && <div className="preparation-choices">
      {titles.map(title => {
        const checked = picked.includes(title);
        const added = drafted.has(title);
        return <label key={title} className="meeting-check">
          <input type="checkbox" checked={checked} disabled={!checked && (added || full)}
            onChange={event => onPick(event.target.checked ? [...picked, title] : picked.filter(item => item !== title))} />
          <span>{title}</span>
          {added && <small>추가됨</small>}
        </label>;
      })}
    </div>}
    <p>제목만 가져오고 개인 메모는 제외해요.<br />담당자와 기한은 추가한 뒤 새로 정하세요.</p>
    {missing && <div className="team-error" role="alert">
      선택한 준비가 변경되었어요.
      <button className="team-text-button" type="button" onClick={() => onPick(selected)}>사라진 제목 선택 해제</button>
    </div>}
    {duplicate && <p className="team-error" role="alert">이미 입력한 제목의 선택을 해제해 주세요.</p>}
    {full && <p role="status">다음 회차 준비는 최대 30개까지 추가할 수 있어요.</p>}
    <div className="preparation-picker-actions">
      <button className="team-secondary" type="button" disabled={full} onClick={() => onAdd([''])}>직접 입력</button>
      <button className="team-primary" type="button" disabled={!selected.length || missing || duplicate}
        onClick={() => { onAdd(selected); onPick([]); }}>
        {selected.length ? '선택한 ' + selected.length + '개 추가' : '선택한 준비 추가'}
      </button>
    </div>
  </div>;
}
