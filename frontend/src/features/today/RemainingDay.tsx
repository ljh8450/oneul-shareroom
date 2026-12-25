import { useEffect, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { toInputTime } from '../../shared/ui/SeoulDate';
import type { RoutinePreview } from './RoutinePanel';
import type { PersonalTask } from './todayApi';

type Row = { id: string; title: string; at: string; kind: '루틴' | '내 준비'; team?: string };

function When({ row, day, first }: { row: Row; day: string; first: boolean }) {
  const [now, setNow] = useState(Date.now);
  const prep = row.kind === '내 준비';
  const sameDay = row.at.startsWith(day);
  const countdown = first && sameDay && !prep;
  useEffect(() => {
    if (!countdown) return;
    const tick = () => setNow(Date.now());
    tick();
    const interval = window.setInterval(tick, 60_000);
    document.addEventListener('visibilitychange', tick);
    return () => {
      clearInterval(interval);
      document.removeEventListener('visibilitychange', tick);
    };
  }, [countdown]);

  if (!row.at) return <span>{prep ? '기한 미정' : '시간 미정'}</span>;
  const minutes = Math.ceil((Date.parse(row.at + ':00+09:00') - now) / 60_000);
  const relative = countdown && minutes >= 0 && minutes < 60
    ? minutes === 0 ? '지금' : minutes + '분 뒤' : null;
  const date = sameDay ? '' : row.at.slice(row.at.slice(0, 4) === day.slice(0, 4) ? 5 : 0, 10).replaceAll('-', '.');
  return <span>
    {date && <small>{date}</small>}
    <time dateTime={row.at + '+09:00'} aria-label={row.at.replace('T', ' ') + ' 서울'}>{row.at.slice(11)}</time>
    {prep ? <small>마감</small> : relative && <small>{relative}</small>}
  </span>;
}

export function RemainingDay({ date, tasks, labels, routines, openRoutine, openPreparation }: {
  date: string; tasks: PersonalTask[]; labels?: Map<string, string>; routines: RoutinePreview | null;
  openRoutine: (id?: string) => void; openPreparation: (id: string) => void;
}) {
  const rows: Row[] = tasks.map(task => ({
    kind: '내 준비', id: task.id, title: task.title, at: toInputTime(task.dueAt),
    team: task.source && labels ? labels.get(task.source.teamId) ?? '팀 이름 확인 불가' : undefined,
  }));
  for (const entry of routines?.pending ?? []) {
    rows.push({ kind: '루틴', id: entry.id, title: entry.title,
      at: entry.startsLocalTime ? date + 'T' + entry.startsLocalTime.slice(0, 5) : '' });
  }
  // These are Seoul wall times. Include the date when ordering overdue or future preparations.
  rows.sort((a, b) => {
    if (!a.at || !b.at) return Number(!a.at) - Number(!b.at);
    return a.at.localeCompare(b.at);
  });

  return <>
    {!!rows.length && <div className="remaining-preview">
      <h3 className="remaining-title">오늘 남은 일 <small>{rows.length}건{rows.length > 3 && ' 중 첫 3건'}</small></h3>
      {rows.slice(0, 3).map((row, index) => <button className="remaining-row" type="button"
        key={row.kind + row.id} data-kind={row.kind} disabled={!labels}
        onClick={() => row.kind === '내 준비' ? openPreparation(row.id) : openRoutine(row.id)}>
        <When row={row} day={date} first={index === 0} />
        <span><strong>{row.title}</strong>{row.team && <small>{row.team}</small>}</span>
        <span className="remaining-kind">{row.kind}</span>
        <MobileIcon name="right" />
      </button>)}
    </div>}
    {!routines && <p className="team-meta" role="status">남은 루틴을 확인하고 있어요.</p>}
    {routines?.failed && <button type="button" className="team-text-button empty-shortcut" onClick={() => openRoutine()}>
      루틴을 불러오지 못했어요. 확인하기<MobileIcon name="right" />
    </button>}
  </>;
}
