// Demo-only records. Names are unique within each list, so links need no account or server IDs.
export const modes = ['데이터 없음', '보통', '많음'] as const;
export type Mode = typeof modes[number];
export type SocialPage = '팀' | '친구' | '알림함';
export const team = '모바일 디자인 스터디';
export const categories = ['팀 공지', '회차', '회의록', '친구·초대', '채팅', '응원'] as const;
type Category = typeof categories[number];
export type Team = { name: string; leader: boolean; members: string[]; meeting?: string; hasPast?: boolean };
export type Contact = {
  name: string; pending: boolean; note: string;
  messages: { mine: boolean; text: string }[];
};
export type Notice = {
  kind: Category; source: string; title: string; text: string; time: string; unread: boolean;
  target: '회차' | '지난 회차' | '멤버' | '요청' | '대화';
};
export type Social = { teams: Team[]; people: Contact[]; notices: Notice[] };
export type Examples = Record<Mode, Social>;
export const pageSize = 8;

const groupNames = [team, '한 달에 한 권', '포트폴리오 프로젝트', '주말 러닝 크루', '목요일 영어 회화',
  '토요일 아침 드로잉', '한강 자전거 모임', '여행 사진 정리', '프론트엔드 접근성 스터디', '브런치 글쓰기'];
const names = ['지우','민준','하린','예준','현우','다현','은호','유나','지안','시우','태현','도윤','지원','가은','수아','하늘',
  '선우','서준','지민','지후','유진','동현','나은','준호','민지','하진','재윤','채원','이든','주원','가을','지혜',
  '시아','수빈','하윤','민규','다인','정우','슬기','소영','하람','태희','정민','승우','다빈','지훈','연우','은별'];
const topics = ['한 손으로 쓰기 편한 앱','읽고 싶은 책 추천하기','프로젝트 소개 다듬기','강변 5km 달리기','여행 영어 연습'];
const notes = ['아침 독서 모임', '', '주말 스터디', '', '러닝 크루'];
const invitations = ['서윤', '지수', '지영', '겨울'];
export const homeNotice = '다음 모임에서 맡은 준비가 있어요';

export function defaultUnread(mode: Mode) {
  return mode === '보통' ? 4 : mode === '많음' ? 13 : 0;
}

function message(name: string, text = '', pending = false): Contact {
  return { name, note: '', pending, messages: text ? [{ mine: false, text }] : [] };
}

function notice(kind: Category, source: string, title: string, target: Notice['target'], text = ''): Notice {
  return { kind, source, title, target, text, unread: true, time: '방금' };
}

export function example(mode: Mode): Social {
  if (mode === '데이터 없음') return { teams: [], people: [], notices: [] };
  const many = mode === '많음';
  const teams: Team[] = Array.from({ length: many ? 41 : 4 }, (_, i) => ({
    name: i === 40 ? '서해 사진 여행' : groupNames[i % groupNames.length] + (i < 10 ? '' : ' ' + Math.ceil((i + 1) / 10) + '기'),
    leader: i % 3 === 0,
    members: i === 0 ? many ? ['하루', '지우', '윤서', ...names.slice(2)] : ['하루', '지우', '윤서']
      : ['하루', '윤서', names[i], names[i + 1]],
    meeting: topics[i % topics.length],
    hasPast: true,
  }));
  const requests = invitations.slice(0, many ? 4 : 1);
  const people = names.slice(0, many ? 37 : 5).map((name, i) => ({
    ...message(name, i % 2 ? '다음 모임에서 봐요!' : '자료 잘 받았어요. 고마워요!'), note: notes[i % 5],
  }));
  const items = [
    notice('회차', team, homeNotice, '회차', '저녁 8시에 만나요. 고른 화면 두 장을 가져와 주세요.'),
    notice('친구·초대', requests[0], '친구 요청이 왔어요', '요청'),
    notice('채팅', names[1], '친구 채팅에 새 메시지가 있어요', '대화'),
    notice('회의록', team, '회의록을 공유했어요', '지난 회차', '첫 화면에서 자주 쓰는 기능을 정리했어요.'),
    notice('응원', names[0], '오늘도 잘하고 있어요!', '대화'),
    notice('팀 공지', teams[1].name, '다음 모임 안내', '회차', '각자 읽고 싶은 책을 한 권씩 골라요.'),
  ];
  people[0].messages.push({ mine: false, text: items[4].title });
  const unread = defaultUnread(mode);
  const notices = Array.from({ length: many ? 42 : items.length }, (_, i) => {
    let item = items[i];
    if (!item) {
      const group = teams[i % teams.length];
      const friend = people[i % people.length];
      if (i < 9) item = notice('친구·초대', requests[i - 5], '친구 요청이 왔어요', '요청');
      else if (i % 4 === 0) item = notice('채팅', friend.name, '친구 채팅에 새 메시지가 있어요', '대화');
      else if (i % 4 === 1) item = notice('회차', group.name, group.meeting!, '회차');
      else if (i % 4 === 2) item = notice('회의록', group.name, '지난 회차 기록을 공유했어요', '지난 회차');
      else item = notice('팀 공지', group.name, '다음 모임 안내', '회차');
    }
    return { ...item, unread: i < unread,
      time: i < 4 ? ['11:02','10:17','09:32','08:47'][i] : i < 10 ? '어제' : Math.floor(i / 6) + 1 + '일 전' };
  });
  return { teams, people: [...requests.map(name => message(name, '', true)), ...people], notices };
}

export function examples(): Examples {
  return { '데이터 없음': example('데이터 없음'), '보통': example('보통'), '많음': example('많음') };
}

// Ignore a damaged social snapshot without discarding existing plans in the same tab.
export function validExamples(value?: Examples): value is Examples {
  if (!value) return false;
  const text = (s: unknown) => typeof s === 'string';
  return modes.every(mode => {
    const data = value[mode];
    return data && Array.isArray(data.teams) && data.teams.every(t => t && text(t.name) && Array.isArray(t.members)
      && t.members.every(text) && typeof t.leader === 'boolean' && (!t.meeting || text(t.meeting)))
      && Array.isArray(data.people) && data.people.every(p => p && text(p.name) && text(p.note) && typeof p.pending === 'boolean'
        && Array.isArray(p.messages) && p.messages.every(m => m && text(m.text) && typeof m.mine === 'boolean'))
      && Array.isArray(data.notices) && data.notices.every(n => n && categories.includes(n.kind) &&
        [n.source, n.title, n.text, n.time].every(text) && typeof n.unread === 'boolean' &&
        ['회차','지난 회차','멤버','요청','대화'].includes(n.target));
  });
}

export function addTeam(data: Social, name: string): Social {
  if (!name || data.teams.some(t => t.name === name)) return data;
  return { ...data, teams: [{ name, members: ['하루'], leader: true }, ...data.teams] };
}

export function updateTeam(data: Social, next: Team): Social {
  return { ...data, teams: data.teams.map(t => t.name === next.name ? next : t) };
}

export function invite(data: Social, group: Team, name: string): Social {
  if (!group.leader || group.members.includes(name) || !data.people.some(p => p.name === name && !p.pending)) return data;
  return { ...updateTeam(data, { ...group, members: [...group.members, name] }),
    notices: [notice('친구·초대', group.name, name + ' 님이 팀 초대를 수락했어요', '멤버'), ...data.notices] };
}

export function connect(data: Social, name: string, accept: boolean): Social {
  if (!name || name === '하루' || data.people.some(p => p.name === name && !p.pending)) return data;
  const people = data.people.filter(p => p.name !== name);
  const notices = data.notices.filter(n => n.target !== '요청' || n.source !== name);
  if (!accept) return { ...data, people, notices };
  return { ...data, people: [message(name, '친구가 되었어요. 반가워요!'), ...people],
    notices: [notice('친구·초대', name, '친구가 되었어요', '대화'), ...notices] };
}

export function updateFriend(data: Social, next: Contact): Social {
  return { ...data, people: data.people.map(p => p.name === next.name ? next : p) };
}

export function markChat(data: Social, name: string): Social {
  return { ...data, notices: data.notices.map(n => n.target === '대화' && n.source === name ? { ...n, unread: false } : n) };
}

export function send(data: Social, friend: Contact, text: string, cheer = false): Social {
  if (friend.pending || !text.trim()) return data;
  const messages = [...friend.messages, { mine: true, text: text.trim() }];
  if (cheer) messages.push({ mine: false, text: '응원 고마워요!' });
  const updated = updateFriend(data, { ...friend, messages });
  return cheer ? { ...updated, notices: [notice('응원', friend.name, '응원 고마워요!', '대화'), ...data.notices] } : updated;
}
