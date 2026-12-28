import { useState } from 'react';
import { CheerIcon } from '../../shared/ui/CheerChoices';
import { StudyAvatar, StudyIcon } from './StudyArt';
import type { StudyFriend, StudyMe } from './types';

function minutes(seconds: number) { return Math.floor(seconds / 60); }
export function duration(seconds: number) {
  if (seconds > 0 && seconds < 60) return seconds + '초';
  const m = minutes(seconds);
  return m < 60 ? m + '분' : Math.floor(m / 60) + '시간' + (m % 60 ? ' ' + (m % 60) + '분' : '');
}

export function StudyStatus({ friend, detail }: { friend: StudyFriend; detail?: boolean }) {
  const { status, elapsedSeconds } = friend;
  if (status === 'FOCUS') return <span className="study-state active"><StudyIcon name="active" size={15}/>
    집중 중{detail && elapsedSeconds != null && elapsedSeconds >= 60 ? ' · ' + duration(elapsedSeconds) + '째' : ''}</span>;
  if (status === 'BREAK') return <span className="study-state resting"><StudyIcon name="coffee" size={15}/>휴식 중</span>;
  if (status === 'IDLE') return <span className="study-state"><StudyIcon name="time" size={15}/>대기 중</span>;
  return <span className="study-state">{friend.week ? <><StudyIcon name="time" size={15}/>시간만 공유</>
    : <><StudyIcon name="lock" size={15}/>공유 안 함</>}</span>;
}

function DayValue({ seconds }: { seconds: number }) {
  const m = minutes(seconds);
  if (seconds > 0 && seconds < 60) return <b>{seconds}<small>초</small></b>;
  return <b>{m >= 60 && <>{Math.floor(m / 60)}<small>시간</small> </>}
    {(m === 0 || m % 60 > 0) && <>{m % 60}<small>분</small></>}</b>;
}

function Week({ friend, week, me }: { friend: StudyFriend; week: (number | null)[]; me: StudyMe }) {
  const [compare, setCompare] = useState(false);
  const [day, setDay] = useState(6);
  const shared = friend.overlapWeek;
  const mutual = shared?.filter((v): v is number => v != null);
  const together = !compare && !!mutual?.length;
  const days = week.map((seconds, i) => {
    const date = new Date(me.date + 'T00:00:00Z');
    date.setUTCDate(date.getUTCDate() + i - 6);
    const short = '일월화수목금토'[date.getUTCDay()];
    const label = (date.getUTCMonth() + 1) + '.' + date.getUTCDate() + ' (' + short + ')';
    return { short, label, seconds: together ? shared?.[i] ?? null : seconds, mine: me.week[i] };
  });
  const shown = week.filter((v): v is number => v != null);
  const max = Math.max(60, ...(together ? mutual ?? [] : shown), ...(compare ? me.week : []));
  const both = week.filter((value, i) => value && me.week[i] > 0).length;
  const overlapped = mutual?.filter(v => v > 0).length;
  const selected = days[day];
  const emptyDay = together && selected.seconds === 0 && (
    week[day] && selected.mine ? '둘 다 공부했어요. 겹친 시간은 1분 미만이에요.' :
    week[day] ? '친구의 기록만 있어요.' : selected.mine ? '내 기록만 있어요.' : '둘 다 1분 이상 기록한 시간이 없어요.');
  const range = shown.length === 7 ? '최근 7일' : '공유한 ' + shown.length + '일';
  const label = (value: number | null) => value == null ? '미공개' : duration(value);
  return <>
    <div className="study-stats">
      <div>오늘 누적{week[6] == null ? <b>미공개</b> : <DayValue seconds={week[6]}/>}</div>
      <div>{range}<DayValue seconds={shown.reduce((total, v) => total + v, 0)}/></div>
      <div>공부한 날<b>{shown.filter(v => v > 0).length}<small>일</small></b></div>
    </div>
    <div className="study-rule"><StudyIcon name="time" size={15}/>
      {friend.mode === 'TIME' ? '마친 집중 시간만 합산해요.' : friend.status === 'FOCUS' ?
        '지금 집중한 시간도 오늘 누적에 포함돼요.' : '쉬는 시간은 누적에 포함되지 않아요.'}
    </div>
    <div className="study-trend" data-shared={together}>
      <div className="study-line">
        <h3>{together ? '동시에 집중한 시간' : '일별 공부 시간'}</h3>
        <button className="study-control study-compare" type="button" role="switch" aria-checked={compare}
          onClick={() => setCompare(!compare)}>나와 비교<span /></button>
      </div>
      {together && <div className="study-line study-shared-total">
        <DayValue seconds={mutual?.reduce((sum, value) => sum + value, 0) ?? 0}/>
        <small>{days[0].label.split(' ')[0]} – {days[6].label.split(' ')[0]}</small>
      </div>}
      <div className="study-chart" data-compare={compare} role="group" aria-label={together ? '최근 7일 함께한 시간' : '최근 7일 공부 시간'}>
        {days.map(({ short, label: date, seconds, mine }, i) =>
          <button type="button" key={i} className="study-control study-day" aria-pressed={i === day}
            aria-label={date + ' ' + (together ? '함께' : friend.displayName) + ' ' + label(seconds) + (compare ? ', 나 ' + duration(mine) : '')}
            onClick={() => setDay(i)}>
            <span className="study-bars">
              {seconds ? <span className="study-bar" style={{ height: (seconds * 100 / max) + '%' }}/>
                : <span className="study-missing">{seconds == null ? '–' : '·'}</span>}
              {compare && <span className="study-bar mine" style={{ height: mine * 100 / max + '%' }}/>}
            </span>
            <span className="study-day-label">{i === 6 ? '오늘' : short}</span>
          </button>)}
      </div>
      <div className="study-legend" aria-live="polite">
        {selected.label}
        <span>{together ? '함께' : friend.displayName} <b>{label(selected.seconds)}</b></span>
        {compare && <span className="mine">나 <b>{duration(selected.mine)}</b></span>}
        {emptyDay && <small>{emptyDay}</small>}
      </div>
    </div>
    <div className="study-pair">
      <div><StudyAvatar/><StudyAvatar id={friend.id}/></div>
      <div>
        <strong>둘 다 공부한 날 {both}일</strong>
        {mutual?.length ? <>
          <strong>동시에 집중한 날 {overlapped}일</strong>
          <small>서로 시간을 공개한 뒤 겹친 구간만 세요. ‘–’는 미공개, ‘·’는 0분이에요.</small>
        </> : <small>서로 시간을 공유하면 그때부터 겹친 시간도 볼 수 있어요.</small>}
      </div>
    </div>
  </>;
}

export function StudyProfile({ friend, me, sent, cheer, close, start, active, minutes }: {
  friend: StudyFriend; me: StudyMe; sent: boolean; cheer: () => void; close: () => void;
  start: () => void; active: boolean; minutes: number;
}) {
  return <section className="study-profile study-surface" aria-label={friend.displayName + ' 공부 개요'}>
    <div className="study-profile-nav">
      <button type="button" className="study-control study-back" onClick={close}><StudyIcon name="left"/>친구 목록</button>
      <button type="button" className="study-mobile-start team-primary" onClick={start}>
        {active ? '내 타이머 보기' : '나도 ' + minutes + '분 시작'}
      </button>
    </div>
    <div className="study-bio">
      <StudyAvatar id={friend.id}/>
      <div><h2>{friend.displayName}</h2>
        {friend.note && <small className="study-note">내 메모 · {friend.note}</small>}
        <StudyStatus friend={friend} detail/>
      </div>
      <button type="button" className="study-control study-cheer" onClick={cheer} aria-haspopup="dialog" disabled={sent}>
        <CheerIcon name={sent ? 'check' : 'spark'}/>{sent ? '응원 완료' : '응원하기'}
      </button>
    </div>
    {friend.week ? <Week key={me.date} friend={friend} week={friend.week} me={me}/> :
      <div className="study-empty">
        <StudyIcon name="lock" size={28}/>
        <strong>{friend.status ? '지금 상태만 공유하고 있어요' : '공개된 공부 기록이 없어요'}</strong>
        <span>{friend.status ? '오늘 누적과 최근 7일 기록은 비공개예요.' : '공부 기록을 공유하지 않아도 응원할 수 있어요.'}</span>
      </div>}
  </section>;
}
