import { MobileIcon } from '../MobileIcon';
import { Empty, initial, Pager, type Controls } from './SocialControls';
import { categories, homeNotice, markChat, pageSize, type Notice } from './social';

const icons = { '팀 공지': 'bell', '회차': 'today', '회의록': 'checkList', '친구·초대': 'addFriend', '채팅': 'chat', '응원': 'heart' } as const;

export function DemoInbox({ data, view, save, show }: Controls) {
  const unread = data.notices.filter(n => n.unread).length;
  const { filter, kind } = view.inbox;
  const matches = data.notices.filter(n => (filter === '전체' || filter === (n.unread ? '안 읽음' : '읽음')) &&
    (kind === '모든 종류' || kind === n.kind));
  const page = Math.min(view.inbox.page, Math.max(0, Math.ceil(matches.length / pageSize) - 1));
  function select(page: number) {
    show({ inbox: { filter, kind, page } }, '알림함');
  }
  function open(notice: Notice) {
    const next = { ...data, notices: data.notices.map(n => n === notice ? { ...n, unread: false } : n) };
    save(notice.target === '대화' ? markChat(next, notice.source) : next);
    if (notice.target === '대화') show({ chat: notice.source }, '친구');
    else if (notice.target === '요청') show({ chat: '', requests: true }, '친구');
    else show({ team: notice.source, tab: notice.target }, '팀');
  }
  return <section className="block demo-inbox">
    <div className="row">
      <div><h2>알림함</h2><small aria-live="polite">읽지 않은 알림 {unread}건</small></div>
      {!!unread && <button className="action" onClick={() => {
        save({ ...data, notices: data.notices.map(n => ({ ...n, unread: false })) }, '모두 읽음으로 표시했어요.');
        show({ inbox: { ...view.inbox, page: 0 } });
      }}><MobileIcon name="checkList" />모두 읽음</button>}
    </div>
    <div className="notice-filters" role="group" aria-label="알림 보기">
      {['전체','안 읽음','읽음'].map(label => <button key={label} aria-pressed={label === filter}
        onClick={() => show({ inbox: { filter: label, kind, page: 0 } })}>{label}</button>)}
      <select aria-label="알림 종류" value={kind}
        onChange={e => show({ inbox: { filter, kind: e.target.value, page: 0 } })}>
        {['모든 종류', ...categories].map(label => <option key={label}>{label}</option>)}
      </select>
    </div>
    {!data.notices.length ? <Empty icon="inbox" title="아직 받은 알림이 없어요">
      <p>친구 소식과 팀 공지가 여기에 모여요.</p>
      <div className="actions">
        <button className="action" onClick={() => show({ chat: '' }, '친구')}>친구 보기</button>
        <button className="action" onClick={() => show({ team: '' }, '팀')}>팀 보기</button>
      </div>
    </Empty> : !matches.length ? <Empty icon="inbox" title={filter === '안 읽음' && !unread
      ? '모든 알림을 읽었어요' : '조건에 맞는 알림이 없어요'}>
      <button className="text-link" onClick={() => show({ inbox: initial.inbox })}>전체 알림 보기</button>
    </Empty> : <>
      <div className="row result-heading">
        <small>{matches.length}건</small>
        {matches.length > pageSize && <select aria-label="알림 페이지" value={page} onChange={e => select(Number(e.target.value))}>
          {Array.from({ length: Math.ceil(matches.length / pageSize) }, (_, i) =>
            <option key={i} value={i}>{i * pageSize + 1}–{Math.min(matches.length, (i + 1) * pageSize)} / {matches.length}건</option>)}
        </select>}
      </div>
      {matches.slice(page * pageSize, (page + 1) * pageSize).map((n,i) => <button key={i}
        className={'alert-row' + (n.title === homeNotice ? ' notification' : '')} data-new={n.unread || undefined} onClick={() => open(n)}>
        <span className={'initial round tone-' + icons[n.kind]} aria-label={n.unread ? '안 읽음' : '읽음'}>
          <MobileIcon name={icons[n.kind]} />
        </span>
        <span className="alert-text">
          <small><b>{n.kind}</b> {n.source}<span>{n.time}</span></small>
          <strong>{n.title}</strong>
          {n.text && <span>{n.text}</span>}
        </span>
        <MobileIcon name="right" />
      </button>)}
      <Pager total={matches.length} page={page} label="알림" select={select} />
    </>}
  </section>;
}
