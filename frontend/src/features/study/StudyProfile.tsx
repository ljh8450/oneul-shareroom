import { useState } from 'react';
import { CheerIcon } from '../../shared/ui/CheerChoices';
import { StudyAvatar, StudyIcon } from './StudyArt';
import type { StudyFriend, StudyMe } from './types';

function minutes(seconds: number) { return Math.floor(seconds / 60); }
export function duration(seconds: number) {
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
  return <b>{m >= 60 && <>{Math.floor(m / 60)}<small>시간</small> </>}
    {(m === 0 || m % 60 > 0) && <>{m % 60}<small>분</small></>}</b>;
}

function Week({ friend, week, me }: { friend: StudyFriend; week: (number | null)[]; me: StudyMe }) {
  const [compare, setCompare] = useState(false);
  const [day, setDay] = useState(6);
  const days = week.map((seconds, i) => {
    const date = new Date(me.date + 'T00:00:00Z');
    date.setUTCDate(date.getUTCDate() + i - 6);
    const short = '일월화수목금토'[date.getUTCDay()];
    const label = (date.getUTCMonth() + 1) + '.' + date.getUTCDate() + ' (' + short + ')';
    return { short, label, seconds, mine: me.week[i] };
  });
  const shown = week.filter((v): v is number => v != null);
  const max = Math.max(3600, Math.ceil(Math.max(...shown, ...(compare ? me.week : [])) / 3600) * 3600);
  const overlap = days.filter(d => d.seconds != null && minutes(d.seconds) > 0 && minutes(d.mine) > 0).length;
  const selected = days[day];
  const range = shown.length === 7 ? '최근 7일' : '공유한 ' + shown.length + '일';
  const label = (value: number | null) => value == null ? '미공개' : duration(value);
  return <>
    <div className="study-stats">
      <div>오늘 누적{week[6] == null ? <b>미공개</b> : <DayValue seconds={week[6]}/>}</div>
      <div>{range}<DayValue seconds={shown.reduce((total, v) => total + v, 0)}/></div>
      <div>공부한 날<b>{shown.filter(v => v >= 60).length}<small>일</small></b></div>
    </div>
    <div className="study-rule"><StudyIcon name="time" size={15}/>
      {friend.mode === 'TIME' ? '마친 집중 시간만 합산해요.' : friend.status === 'FOCUS' ?
        '지금 집중한 시간도 오늘 누적에 포함돼요.' : '쉬는 시간은 누적에 포함되지 않아요.'}
    </div>
    <div className="study-trend">
      <div className="study-line">
        <h3>일별 공부 시간</h3>
        <button className="study-control study-compare" type="button" role="switch" aria-checked={compare}
          onClick={() => setCompare(!compare)}>나와 비교<span /></button>
      </div>
      <div className="study-chart" data-compare={compare} role="group" aria-label="최근 7일 공부 시간">
        {days.map(({ short, label: date, seconds, mine }, i) =>
          <button type="button" key={i} className="study-control study-day" aria-pressed={i === day}
            aria-label={date + ' ' + friend.displayName + ' ' + label(seconds) + (compare ? ', 나 ' + duration(mine) : '')}
            onClick={() => setDay(i)}>
            <span className="study-bars">
              <span className="study-bar" style={{ height: ((seconds ?? 0) * 100 / max) + '%' }}>
                {(!compare || seconds == null) && <b>{seconds == null ? '–' :
                  Math.floor(seconds / 3600) + ':' + String(minutes(seconds) % 60).padStart(2,'0')}</b>}
              </span>
              {compare && <span className="study-bar mine" style={{ height: mine * 100 / max + '%' }}/>}
            </span>
            <span className="study-day-label">{i === 6 ? '오늘' : short}</span>
          </button>)}
      </div>
      <div className="study-legend" aria-live="polite">
        {selected.label}
        <span>{friend.displayName} <b>{label(selected.seconds)}</b></span>
        {compare && <span className="mine">나 <b>{duration(selected.mine)}</b></span>}
      </div>
    </div>
    <div className="study-pair">
      <div><StudyAvatar/><StudyAvatar id={friend.id}/></div>
      <div><strong>{overlap ? range + ' 중 ' + overlap + '일은 둘 다 공부했어요' : '둘 다 공부한 날을 모아 봐요'}</strong>
        <small>같은 날 각자 1분 이상 공부한 날이에요.</small>
        {shown.length !== 7 && <small>공유 전 날짜는 ‘–’로 표시해요.</small>}
      </div>
    </div>
  </>;
}

export function StudyProfile({ friend, me, sent, cheer, close, start, active, minutes }: {
  friend: StudyFriend; me: StudyMe; sent: boolean; cheer: () => void; close: () => void;
  start: () => void; active: boolean; minutes: number;
}) {
  return <section className="study-profile study-surface" aria-label={friend.displayName + ' 공부 개요'}>
    <button type="button" className="study-control study-back" onClick={close}><StudyIcon name="left"/>친구 목록</button>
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
    <button type="button" className="study-mobile-start team-primary" onClick={start}>
      {active ? '내 타이머 보기' : '나도 ' + minutes + '분 시작'}
    </button>
  </section>;
}
