import { useLayoutEffect, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { CheerSymbol, cheerText } from '../../shared/ui/CheerChoices';
import { toInputTime } from '../../shared/ui/SeoulDate';
import type { Interaction } from './Interactions';
import type { InboxNotice } from './noticeApi';

const activity = {
  FRIEND_REQUEST: ['친구 요청이 왔어요', '친구 요청 확인', 'addFriend'],
  FRIEND_ACCEPTED: ['친구가 되었어요', '친구와 대화하기', 'team'],
  FRIEND: ['친구 채팅에 새 메시지가 있어요', '친구 채팅 열기', 'chat'],
  TEAM: ['팀 채팅에 새 메시지가 있어요', '팀 채팅 열기', 'chat'],
  MEETING: ['통화 채팅에 새 메시지가 있어요', '통화 채팅 열기', 'phone'],
  CHEER: ['응원을 받았어요', '응원 열기', 'heart'],
} as const;

type Entry = { at: string; unread: boolean; key: string } & (
  { interaction: Interaction } | { notice: InboxNotice }
);

export const noticeTypes = ['팀 공지', '회차', '회의록'];
export const allTypes = '모든 종류';
export const inboxTypes = [allTypes, ...noticeTypes, '친구·초대', '채팅', '응원'];
export const pageSize = 8;

function category(entry: Entry) {
  if ('notice' in entry) return entry.notice.publicationId ? '회의록' : entry.notice.meetingId ? '회차' : '팀 공지';
  const item = entry.interaction;
  if (item.kind === 'CHEER' || (item.kind === 'FRIEND' && item.cheer)) return '응원';
  if (item.kind === 'FRIEND_REQUEST' || item.kind === 'FRIEND_ACCEPTED' ||
      (item.kind === 'FRIEND' && item.teamInvitation)) return '친구·초대';
  return '채팅';
}

export function inboxPage(notices: InboxNotice[], interactions: Interaction[],
    filter: string, type: string, requestedPage: number) {
  const entries: Entry[] = [
    ...interactions.map(item => ({ interaction: item, at: item.happenedAt, unread: item.unread, key: 'activity-' + item.id })),
    ...notices.map(item => ({ notice: item, at: item.createdAt, unread: !item.readAt, key: 'notice-team-' + item.id })),
  ];
  const matches = entries.filter(entry => (filter === '전체' || filter === (entry.unread ? '안 읽음' : '읽음'))
    && (type === allTypes || category(entry) === type)).sort((a,b) => Date.parse(b.at) - Date.parse(a.at));
  const pages = Math.max(1, Math.ceil(matches.length / pageSize));
  const page = Math.min(requestedPage, pages - 1);
  const days = new Map<string, Entry[]>();
  for (const entry of matches.slice(page * pageSize, (page + 1) * pageSize)) {
    const date = toInputTime(entry.at).slice(0, 10);
    if (!days.has(date)) days.set(date, []);
    days.get(date)!.push(entry);
  }
  return { days, page, pages, total: matches.length };
}

export function dayLabel(date: string, today: string) {
  if (date === today) return '오늘';
  if (Date.parse(today) - Date.parse(date) === 86_400_000) return '어제';
  const [year, month, day] = date.split('-');
  return (today.startsWith(year) ? '' : year + '년 ') + Number(month) + '월 ' + Number(day) + '일';
}

function NoticePreview({ id, title, body }: { id: string; title: string; body: string }) {
  const heading = useRef<HTMLElement>(null);
  const paragraph = useRef<HTMLParagraphElement>(null);
  const [expandable, setExpandable] = useState(false);
  const [expanded, setExpanded] = useState(false);
  useLayoutEffect(() => {
    const elements = [heading.current!, paragraph.current!];
    // The same notice may fit on desktop and wrap on a phone.
    // A third body line takes less room than an extra disclosure button.
    const measure = () => setExpandable(elements.some((element, index) =>
      element.scrollHeight > Math.ceil((index === 0 ? 2 : 3) * parseFloat(getComputedStyle(element).lineHeight))));
    measure();
    const observer = new ResizeObserver(measure);
    elements.forEach(element => observer.observe(element));
    return () => observer.disconnect();
  }, [body, title]);
  return <>
    <strong ref={heading} id={id + '-title'} className={expandable && !expanded ? 'collapsed' : ''}>{title}</strong>
    <p ref={paragraph} id={id + '-body'} className={'inbox-body' + (expandable && !expanded ? ' collapsed' : '')}>{body}</p>
    {expandable && <button type="button" className="inbox-expand" aria-expanded={expanded}
      aria-controls={id + '-title ' + id + '-body'} onClick={() => setExpanded(!expanded)}>
      {expanded ? '접기' : '공지 더 보기'}
    </button>}
  </>;
}

export function InboxRow({ entry, teamName, disabled, onOpen }: {
  entry: Entry; teamName?: string; disabled: boolean; onOpen: () => void;
}) {
  const notice = 'notice' in entry ? entry.notice : null;
  const friend = 'interaction' in entry && entry.interaction.kind === 'FRIEND' ? entry.interaction : null;
  const cheer = friend?.cheer;
  const [title, action, icon] = cheer ? [cheerText[cheer], '응원 읽음 처리', 'cheer'] as const
    : friend?.teamInvitation ? ['팀 초대장이 왔어요', '친구 채팅 열기', 'team'] as const
    : 'interaction' in entry ? activity[entry.interaction.kind]
    : [entry.notice.title, entry.notice.publicationId ? '회의록 열기' : entry.notice.meetingId ? '회차 열기' : '팀 열기',
       entry.notice.publicationId ? 'checkList' : entry.notice.meetingId ? 'today' : 'bell'] as const;
  const source = 'interaction' in entry ? entry.interaction.label : teamName;
  const seoul = toInputTime(entry.at);
  const time = (notice ? '발행 ' : '') + seoul.replace('T', ' ') + ' · 서울';
  return <li className={'notice-row' + (entry.unread ? ' notice-unread' : '') + (cheer ? ' friend-cheer-notice' : '')}>
    <span className={'inbox-symbol inbox-' + icon} aria-hidden="true">
      {icon === 'cheer' ? <CheerSymbol phrase={title}/> : <MobileIcon name={icon}/>}
    </span>
    <div className="inbox-content">
      <div className="inbox-source">
        <span>{notice && <span className="inbox-type">{category(entry)}</span>}<span id={entry.key}>{source}</span></span>
        <time dateTime={entry.at} title={time} aria-label={time}>
          {notice && <span className="inbox-published">발행 </span>}{seoul.slice(11)}
        </time>
      </div>
      {(!cheer || entry.unread) && <span hidden id={entry.key + '-state'}>{entry.unread ? '읽지 않음' : '읽음'}</span>}
      {notice?.body ? <NoticePreview id={entry.key} title={title} body={notice.body}/>
        : <strong id={entry.key + '-title'}>{title}</strong>}
    </div>
    {cheer && !entry.unread ? <span className="cheer-seen">읽음</span>
      : <button type="button" className="inbox-open" aria-label={action} title={action}
        aria-describedby={`${entry.key} ${entry.key}-state ${entry.key}-title`} disabled={disabled} onClick={onOpen}>
        {cheer ? '확인' : <MobileIcon name="right"/>}
      </button>}
  </li>;
}
