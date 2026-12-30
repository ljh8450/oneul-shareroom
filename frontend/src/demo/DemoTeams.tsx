import { useState } from 'react';
import { MobileIcon } from '../MobileIcon';
import { label, preparation, type Item } from './planner';
import { addTeam, invite, team, updateTeam, type Team } from './social';
import { Badge, blank, Directory, Empty, NameSheet, type Controls } from './SocialControls';

export function DemoTeams({ data, view, save, show, meeting, taken, take }: Controls & {
  meeting: Item; taken?: Item; take: () => void;
}) {
  const [creating, setCreating] = useState(false);
  const group = data.teams.find(t => t.name === view.team);
  const open = (name: string) => show({ team: name, tab: '회차' }, '팀');
  if (!group) return <>
    <div className="row">
      <h2>내 팀</h2>
      <button className="action solid" onClick={() => setCreating(true)}><MobileIcon name="plus" />팀 만들기</button>
    </div>
    <section className="block">
      <h3>참여 중인 팀 <span>{data.teams.length}</span></h3>
      {data.teams.length ? <Directory label="팀" items={data.teams} describe={t => t.name} always
        memory={{ state: view.teamSearch, change: teamSearch => show({ teamSearch }) }}>
        {t => <button className="directory-link" key={t.name} onClick={() => open(t.name)}>
          <Badge name={t.name} /><b>{t.name}</b><span className="role">{t.leader ? '팀장' : '멤버'}</span>
          <MobileIcon name="right" />
        </button>}
      </Directory> : <Empty icon="team" title="아직 참여한 팀이 없어요">
        <p>팀을 만들고 친구를 초대해 보세요.</p>
      </Empty>}
    </section>
    {creating && <NameSheet title="팀 만들기" label="팀 이름" hint="예) 토요일 독서 모임" submit="팀 생성"
      close={() => setCreating(false)} save={name => {
        const next = addTeam(data, name);
        if (next === data) return '이미 참여 중인 팀 이름이에요.';
        save(next, '팀을 만들었어요.');
        show({ team: name, teamSearch: blank, tab: '회차' }, '팀');
      }} />}
  </>;

  const tabs = ['회차', '지난 회차', '멤버', '초대'] as const;
  const study = group.hasPast && group.name === team;
  return <>
    <button className="back" onClick={() => open('')}><MobileIcon name="right" />내 팀</button>
    <div className="row">
      <h2 className="group-name">{group.name}</h2>
      <span className="role">{group.leader ? '팀장' : '멤버'}</span>
    </div>
    <div className="team-tabs" role="group" aria-label="팀 보기">
      {tabs.filter(t => group.leader || t !== '초대').map(tab =>
        <button aria-pressed={view.tab === tab} key={tab} onClick={() => show({ tab })}>{tab}</button>)}
    </div>
    {view.tab === '회차' && <>
      <section className="block meeting-card">
        <small>현재 회차</small>
        {group.meeting ? <>
          <h3>{group.meeting}</h3>
          {study && <p className="when"><MobileIcon name="today" />{label(meeting.date)} · {meeting.time}</p>}
          <p>{study ? '각자 고른 앱 화면을 보며 한 손으로 조작하기 편한 이유를 나눠요.'
            : '참여 멤버 ' + group.members.length + '명'}</p>
        </> : <>
          <h3>예정된 모임이 없어요</h3>
          <button className="action solid" onClick={() => setCreating(true)}>첫 회차 만들기</button>
        </>}
      </section>
      {study ? <section className="block">
        <h3>내가 맡은 준비</h3>
        <p>{preparation}</p>
        <button className="primary wide" onClick={take}>{taken ? '담은 준비 보기' : '내 오늘에 담기'}<MobileIcon name="right" /></button>
      </section> : <button className="text-link wide" onClick={() => show({ tab: group.leader ? '초대' : '멤버' })}>
        {group.leader ? '친구 초대' : '멤버 보기'}<MobileIcon name="right" /></button>}
      {creating && <NameSheet title="첫 회차 만들기" label="모임 이름" hint="예) 이달에 읽은 책" submit="회차 만들기"
        close={() => setCreating(false)} save={name => save(updateTeam(data, { ...group, meeting: name }), '회차를 만들었어요.')} />}
    </>}
    {view.tab === '지난 회차' && <section className="block">
      <h3>지난 회의록</h3>
      {study ? <><p><b>첫 화면의 우선순위</b></p><p>자주 쓰는 기능을 정리했어요. 다음에는 각자 편하게 쓴 앱을 소개해요.</p></>
        : <p>{group.hasPast ? '모임 목표와 다음에 나눌 주제를 정했어요.' : '아직 지난 회차가 없어요.'}</p>}
    </section>}
    {view.tab === '멤버' && <section className="block">
      <h3>멤버 <span>{group.members.length}</span></h3>
      <Directory key="members" label="멤버" items={group.members} describe={name => name}>{name =>
        <div className="directory-link" key={name}>
          <Badge name={name} round /><b>{name}{name === '하루' && ' (나)'}</b>
          {(group.leader ? name === '하루' : name === '윤서') && <span className="role">팀장</span>}
        </div>}
      </Directory>
    </section>}
    {view.tab === '초대' && group.leader && <Invite {...{ data, view, save, show, group }} />}
  </>;
}

function Invite({ data, save, show, group }: Controls & { group: Team }) {
  const friends = data.people.filter(p => !p.pending && !group.members.includes(p.name));
  return <section className="block">
    <h3>친구 초대</h3>
    {friends.length ? <>
      <p>체험에서는 초대한 친구가 바로 참여해요.</p>
      <Directory label="친구" items={friends} describe={p => p.name}>{p =>
        <div key={p.name} className="directory-link">
          <Badge name={p.name} round /><b>{p.name}</b>
          <button className="action" aria-label={p.name + ' 님 초대'}
            onClick={() => save(invite(data, group, p.name), p.name + ' 님이 팀에 참여했어요.')}>초대</button>
        </div>}
      </Directory>
    </> : <><p>지금 초대할 수 있는 친구가 없어요.</p>
      <button className="action" onClick={() => show({ chat: '' }, '친구')}>친구 보기</button></>}
  </section>;
}
