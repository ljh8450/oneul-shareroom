import { useCallback, useEffect, useRef, useState } from 'react';
import { friendsPath, navigateTo } from '../../teamEntry';
import { readTeamJson } from '../../shared/api/http';
import { withTimeout } from '../../shared/api/session';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import { PageHeading } from '../../shared/ui/PageHeading';
import { FriendCheer } from '../chat/FriendCheer';
import { useChangeRefresh } from '../notice/InboxBadge';
import { FocusTimer } from '../today/FocusTimer';
import { StudyAvatar, StudyIcon } from './StudyArt';
import { duration, StudyProfile, StudyStatus } from './StudyProfile';
import { modes, StudySharingDialog } from './StudySharingDialog';
import type { StudyBoard, StudyFriend } from './types';
import desk from './desk.svg';
import './study.css';

const phone = matchMedia('(max-width:767px)');
const clock = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', hourCycle: 'h23', hour: '2-digit', minute: '2-digit' });

function FriendItem({ friend, selected, select }: { friend: StudyFriend; selected: boolean; select: () => void }) {
  const today = friend.week?.[6];
  const total = today != null ? duration(today) : friend.mode === 'STATUS' ? '상태만 공유' : '비공개';
  const amount = friend.overlapWeek?.[6];
  const overlap = amount ? '함께 ' + duration(amount) : '';
  const state = friend.status === 'FOCUS' ? '집중 중' : friend.status === 'BREAK' ? '휴식 중' : '';
  return <button type="button" className="study-person study-control" aria-pressed={selected}
    aria-label={[friend.displayName + ' 공부 개요', friend.note, state, overlap, today != null ? '오늘 ' + total : total].filter(Boolean).join(' · ')}
    onClick={select}>
    <StudyAvatar id={friend.id}/>
    <span className="study-identity">
      <strong>{friend.displayName}</strong>
      {friend.note && <small className="study-note">{friend.note}</small>}
      <span className="study-condition"><StudyStatus friend={friend}/>{overlap && <small>{overlap}</small>}</span>
    </span>
    {today != null ? <b>{total}</b> : <small>{total}</small>}
    <StudyIcon name="right" size={15}/>
  </button>;
}

export default function StudyPage({ accountId, checkSession }: { accountId: string; checkSession: () => void }) {
  const [revision, refresh] = useState(0);
  const [selected, setSelected] = useState('');
  const [sharing, setSharing] = useState(false);
  const [cheer, setCheer] = useState('');
  const [sent, setSent] = useState('');
  const [notice, notify] = useState('');
  const [minutes, setMinutes] = useState(25);
  const [active, setActive] = useState(false);
  const [startSignal, start] = useState(0);
  const [mobile, setMobile] = useState(phone.matches);
  const [hidden, setHidden] = useState(document.hidden);
  const previousRow = useRef<HTMLButtonElement | null>(null);
  const returnPosition = useRef(0);
  const read = useCallback((signal: AbortSignal) => withTimeout(signal, 18000, async child => {
    const data = await readTeamJson<StudyBoard>('/api/study/friends', child, accountId);
    return { ...data, checkedAt: data.now };
  }), [accountId]);
  const query = useTeamQuery(read, !hidden, checkSession, !hidden, revision);
  const failed = query.result.kind === 'error' || (query.result.kind === 'ready' && !!query.result.refreshFailure);
  const board = !failed && !hidden && query.result.kind === 'ready' ? query.result.data : null;
  const people = board?.friends ?? [];
  const friend = people.find(f => f.id === selected) ?? (mobile ? undefined : people[0]);
  const focused = people.filter(f => f.status === 'FOCUS');
  const recipient = people.find(f => f.id === cheer);
  useChangeRefresh('friends-changed', !hidden, query.checking, refresh);

  useEffect(() => {
    function visibility() {
      setHidden(document.hidden);
      if (document.hidden) { setCheer(''); setSharing(false); notify(''); }
    }
    function resize() { setMobile(phone.matches); }
    function back() {
      if (!history.state?.studyDetail) {
        setSelected('');
        if (phone.matches) requestAnimationFrame(() => {
          previousRow.current?.focus({ preventScroll: true });
          window.scrollTo(0, returnPosition.current);
        });
      }
    }
    document.addEventListener('visibilitychange', visibility);
    phone.addEventListener('change', resize);
    window.addEventListener('popstate', back);
    return () => {
      document.removeEventListener('visibilitychange', visibility);
      phone.removeEventListener('change', resize);
      window.removeEventListener('popstate', back);
    };
  }, []);
  useEffect(() => {
    if (hidden || query.checking || !board) return;
    const ms = board.session || people.some(f => f.status === 'FOCUS') ? 30000 : 60000;
    const nextDay = Date.parse(board.date + 'T00:00:00+09:00') + 86400000 - Date.parse(board.now);
    const timeout = window.setTimeout(() => refresh(v => v + 1), Math.min(ms, Math.max(1000, nextDay + 300)));
    return () => window.clearTimeout(timeout);
  }, [board, hidden, query.checking, people]);
  useEffect(() => {
    if (failed) { setSharing(false); setCheer(''); notify(''); }
    if (board && selected && !board.friends.some(f => f.id === selected)) {
      setSelected(''); setCheer(''); notify('친구 목록이 변경됐어요.');
    }
  }, [board, failed, selected]);
  useEffect(() => {
    if (!notice && !sent) return;
    const timeout = window.setTimeout(() => { notify(''); setSent(''); }, 3500);
    return () => window.clearTimeout(timeout);
  }, [notice, sent]);

  function closeProfile() {
    if (history.state?.studyDetail) history.back();
    else setSelected('');
  }
  const showProfile = mobile && !!friend;
  const sharingLabel = board && board.sharing.mode !== 'PRIVATE'
    ? board.sharing.friendIds.length + '명 · ' + modes[board.sharing.mode] : modes.PRIVATE;
  const heading = <div className="team-page-heading study-heading" data-detail={showProfile}>
    <PageHeading>같이 공부</PageHeading>
    <button type="button" className="study-control study-chat" onClick={() => navigateTo(friendsPath)}>
      <StudyIcon name="chat" size={19}/>친구 채팅
    </button>
  </div>;
  if (!board) return <>{heading}
    {failed ? <section className="team-card" role="alert">
      <p>공부 기록을 확인하지 못했어요. 연결을 확인하고 다시 시도해 주세요.</p>
      <button className="team-secondary" type="button" disabled={query.checking} onClick={query.reload}>다시 시도</button>
    </section> : <p role="status">공부 기록을 확인하고 있어요.</p>}
  </>;

  return <>
    {heading}
    {notice && <p className="team-message" role="status">{notice}</p>}
    <div className="study-layout" data-detail={showProfile}>
      <div className="study-main" hidden={showProfile}>
        <FocusTimer key={accountId} accountId={accountId} study={board} checkSession={checkSession}
          onStudyChange={me => {
            if (me.date !== board.date) { query.reload(); return; }
            if (board.friends.some(f => f.overlapWeek)) refresh(v => v + 1);
            query.update(current => Date.parse(current.now) > Date.parse(me.now) ? current : { ...current, ...me });
          }}
          onActiveChange={setActive} onMinutesChange={setMinutes} startSignal={startSignal}
          studying={focused.length === 1 ? focused[0].displayName + ' 님이 집중 중이에요' :
            focused.length ? '친구 ' + focused.length + '명이 집중 중이에요' : undefined}
          artwork={<img src={desk} alt=""/>}
          sharingControl={<button type="button" aria-label={'내 공유 설정 · ' + sharingLabel} aria-haspopup="dialog"
            onClick={() => setSharing(true)}>
            <StudyIcon name={board.sharing.mode === 'PRIVATE' ? 'lock' : 'people'} size={15}/>{sharingLabel}<StudyIcon name="down" size={15}/>
          </button>}/>
        <section className="study-list study-surface" aria-label="공부 친구 목록">
          <div className="study-line study-list-head">
            <h2>친구 <b>{people.length}명</b></h2>
            <span className="study-state active">집중 중 {focused.length}명</span>
            <button type="button" className="study-control" aria-label="새로고침" onClick={query.reload} disabled={query.checking}>
              {clock.format(new Date(board.checkedAt))} 기준 <StudyIcon name="refresh" size={15}/>
            </button>
          </div>
          {people.length ? <>
            <div className="study-list-cols"><span>이름과 상태</span><span>오늘 누적</span></div>
            {people.map(f => <FriendItem key={f.id} friend={f} selected={friend?.id === f.id}
              select={() => {
                if (mobile) {
                  previousRow.current = document.activeElement instanceof HTMLButtonElement ? document.activeElement : null;
                  returnPosition.current = window.scrollY;
                  history.pushState({ studyDetail: true }, '', location.href);
                  window.scrollTo(0, 0);
                  requestAnimationFrame(() => document.querySelector<HTMLButtonElement>('.study-back')?.focus({preventScroll:true}));
                }
                notify('');
                setSelected(f.id);
              }}/>)}
          </> : <div className="study-empty">
            <StudyIcon name="people" size={30}/>
            <strong>친구와 함께 공부해 보세요</strong>
            <span>친구가 없어도 내 타이머는 바로 시작할 수 있어요.</span>
            <a className="team-text-link" href={friendsPath}>친구 추가하러 가기</a>
          </div>}
        </section>
      </div>
      {friend && <StudyProfile key={friend.id} friend={friend} me={board} sent={sent === friend.id}
        close={closeProfile} cheer={() => setCheer(friend.id)} minutes={minutes} active={active}
        start={() => {
          if (!active) start(v => v + 1);
          returnPosition.current = 0;
          previousRow.current = null;
          closeProfile();
        }}/>}
    </div>
    {sharing && <StudySharingDialog board={board} accountId={accountId} checkSession={checkSession}
      close={() => setSharing(false)} reload={() => {
        setSharing(false); notify('현재 공유 설정을 다시 확인해 주세요.'); query.reload();
      }} saved={data => {
        query.update(() => ({ ...data, checkedAt: data.now })); setSharing(false);
        notify(data.sharing.mode === 'PRIVATE' ? '이제 내 공부는 나만 볼 수 있어요.' :
          data.sharing.friendIds.length + '명에게 ' + modes[data.sharing.mode] + ' 공유를 적용했어요.');
      }}/>}
    {recipient && <FriendCheer key={recipient.id} friend={recipient} accountId={accountId} checkSession={checkSession}
      close={() => setCheer('')} sent={() => {
        setCheer(''); setSent(recipient.id); notify(recipient.displayName + ' 님에게 응원을 보냈어요.');
      }} unavailable={() => { setCheer(''); notify('친구 목록이 변경됐어요.'); query.reload(); }}/>}
  </>;
}
