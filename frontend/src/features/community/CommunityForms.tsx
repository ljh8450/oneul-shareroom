import { useState } from 'react';
import { Card, Segments, Select } from './CommunityCard';
import { date, intents, kinds, reasons, rhythms, slots, status, styles, topics } from './community';
import type { Application, Board, Draft, Screen } from './community';

export type Save = (path: string, body: Record<string,unknown>, message: string,
  next?: 'feed' | 'mine', destination?: Draft['kind']) => void;
type Main = {board: Board; go: (screen: Screen) => void};

export function Publish({board, teamId, initialKind, go, save}:
    Main & {teamId?: string; initialKind: Draft['kind']; save: Save}) {
  const [draft, set] = useState<Draft>({kind:initialKind, topic:'GENERAL', slot:'EVENING', rhythm:'WEEKDAY', style:'FOCUS'});
  const [chosen, choose] = useState(teamId ?? '');
  const team = board.teams.find(t => t.id === chosen);
  const isTeam = draft.kind === 'TEAM';
  const exists = board.mine.some(own => own.post.kind === draft.kind);
  return <div className="cb-write">
    <div className="cb-stack">
      <h3>누구와 공부할까요?</h3>
      <Segments label="모집 대상" values={kinds} value={draft.kind} change={kind => set({...draft,kind})}/>
      {exists ? <>
        <p>이 유형의 모집글이 이미 있어요. 진행 중인 글을 마감한 후 새로 올릴 수 있어요.</p>
        <button type="button" onClick={() => go({view:'mine'})}>내 모집글 보기</button>
      </> : isTeam && !board.teams.length ? <p>팀장만 팀원을 모집할 수 있어요. 내 팀에서 스터디 팀을 먼저 만들어 주세요.</p>
        : <>
          {isTeam && <label className="cb-field"><span>모집할 팀</span>
            <select value={team?.id ?? ''} onChange={event => choose(event.currentTarget.value)}>
              <option value="">내가 팀장인 팀 선택</option>
              {board.teams.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
            </select>
          </label>}
          <div className="cb-pair">
            <Select label="주제" value={draft.topic} values={topics} change={topic => set({...draft,topic})}/>
            <Select label="시간대" value={draft.slot} values={slots} change={slot => set({...draft,slot})}/>
          </div>
          <Select label="공부 주기" value={draft.rhythm} values={rhythms} change={rhythm => set({...draft,rhythm})}/>
          <Select label="공부 방식" value={draft.style} values={styles} change={style => set({...draft,style})}/>
        </>}
    </div>
    {!exists && (!isTeam || board.teams.length > 0) && <div className="cb-stack">
      <h3>미리보기</h3>
      <Card post={draft}/>
      <p>위 카드만 로그인한 회원에게 7일간 보여요. {isTeam && team && <strong>{team.name} · </strong>}
        {isTeam ? '팀 이름과 내 표시 이름은 승인한 신청자에게만 보여요.' : '내 표시 이름은 승인한 신청자에게만 보여요.'}</p>
      <small>각 유형에 한 글씩, 24시간에 총 4개까지 올릴 수 있어요. 내 활동에서 언제든 마감할 수 있어요.</small>
      <button type="button" disabled={isTeam && !team} className="cb-primary" onClick={() =>
        save('/posts', {...draft, ...(isTeam ? {teamId:team?.id} : {}), agree:true}, '모집글을 올렸어요. 내 활동에서 신청을 확인하세요.')}>
        동의하고 7일간 게시</button>
    </div>}
  </div>;
}

function summary(item: Application) {
  const post = item.post;
  return [kinds[post.kind], topics[post.topic], rhythms[post.rhythm], slots[post.slot]].join(' · ');
}

export function Activity({board, go}: Main) {
  return <div className="cb-stack">
    <h3>내 모집글</h3>
    {!board.mine.length ? <p>진행 중인 모집이 없어요.</p> : <div className="cb-grid">
      {board.mine.map(({post,teamName}) => {
        const people = board.received.filter(item => item.post.id === post.id);
        return <Card key={post.id} post={post}>
          {teamName && <p><strong>{teamName}</strong></p>}
          <div className="cb-line"><b>받은 신청 {people.length} / 8</b>
            <button type="button" onClick={() => go({view:'close',id:post.id})}>모집 마감</button></div>
          {people.map(item => <div key={item.id} className="cb-request">
            <strong>{item.displayName}</strong>
            <p>{intents[item.intent]}</p>
            <div className="cb-line"><small>{status[item.status]}</small>
              <button type="button" className="cb-accent" onClick={() => go({view:'review',id:item.id})}>
                {item.status === 'PENDING' ? '신청 검토' : '승인 관리'}</button></div>
          </div>)}
        </Card>;
      })}
    </div>}
    <h3>보낸 신청</h3>
    {!board.sent.length ? <p>아직 확인할 신청이 없어요.</p> : <div className="cb-grid">
      {board.sent.map(item => <div key={item.id} className="cb-sent">
        <small>{summary(item)}</small>
        <div className="cb-line"><b>{status[item.status]}</b>
          {(item.status === 'PENDING' || item.status === 'APPROVED') &&
            <button type="button" className="cb-accent" onClick={() => go({view:'join', id:item.id})}>
              {item.status === 'PENDING' ? '신청 관리' : '참여 확인'}</button>}</div>
      </div>)}
    </div>}
    <small>마감·만료된 모집글과 신청은 목록에서 사라져요. 참여한 친구와 팀은 그대로 유지돼요.</small>
    {!!board.blocks.length && <details><summary>커뮤니티 차단 관리 · {board.blocks.length}</summary>
      {board.blocks.map(b => <div className="cb-line" key={b.id}>
        <span>{date.format(new Date(b.createdAt))} 차단 · {b.id.slice(0,6)}</span>
        <button type="button" onClick={() => go({view:'unblock',id:b.id})}>차단 해제</button>
      </div>)}
    </details>}
  </div>;
}

const blocked = '커뮤니티에서 서로의 글·신청을 숨기고 진행 중인 신청을 취소해요. 기존 친구·팀·채팅은 유지돼요.';
const blockMessage = '커뮤니티에서 차단했어요. 내 활동에서 차단을 해제할 수 있어요.';
function joining(team: boolean, owner: boolean) {
  if (team) return owner
    ? '내 표시 이름과 팀 이름을 신청자에게 보여줘요. 상대가 참여하면 팀 멤버로 기존 팀 채팅과 공유 파일을 볼 수 있어요.'
    : '참여하면 팀 멤버가 돼요. 내 표시 이름이 팀에 공개되고 기존 팀 채팅과 공유 파일을 볼 수 있어요.';
  return owner
    ? '내 표시 이름을 신청자에게 보여줘요. 상대가 최종 확인하면 친구가 되어 둘이 채팅할 수 있어요. 공부 기록은 공유되지 않아요.'
    : '친구가 되면 둘이 채팅할 수 있어요. 공부 기록은 별도로 공유를 켜야 보여요.';
}

export function Detail({screen,board,back,save}:
    {screen: Extract<Screen,{id:string}>; board: Board; back: () => void; save: Save}) {
  const [intent, setIntent] = useState<keyof typeof intents>('ROUTINE');
  const [reason, setReason] = useState<keyof typeof reasons>('SPAM');
  const [blocking, setBlocking] = useState(false);
  const {view,id} = screen;
  const item = (view === 'review' ? board.received : board.sent).find(a => a.id === id);
  const post = view === 'close' ? board.mine.find(own => own.post.id === id)?.post
    : view === 'review' || view === 'join' ? item?.post : board.posts.find(p => p.id === id);
  const path = view === 'review' || view === 'join' ? '/applications/' + id : '/posts/' + id;
  const isTeam = post?.kind === 'TEAM';
  const approved = item?.status === 'APPROVED';
  const moderationPath = view === 'join' && post ? '/posts/' + post.id : path;
  const block = blocking ? <>
    <p>{blocked}</p>
    <button type="button" className="cb-danger" onClick={() => save(moderationPath,{action:'BLOCK'},blockMessage)}>차단 확인</button>
    <button type="button" onClick={() => setBlocking(false)}>취소</button>
  </> : <button type="button" onClick={() => setBlocking(true)}>커뮤니티에서 차단</button>;
  const report = <>
    <Select label="신고 사유" value={reason} values={reasons} change={setReason}/>
    <p>이 글을 숨기고 {view === 'join' && '신청을 취소해요. '}글 번호와 사유를 고객지원에 보내요. 접수 후 운영자 검토를 기다려야 해요.</p>
    <button type="button" className="cb-danger" onClick={() => save(moderationPath,{action:'FLAG',reason},
      '신고를 접수했어요. 아직 운영자 검토 전이에요. 고객지원에서 확인할 수 있어요.',view === 'join' ? 'mine' : 'feed')}>신고하고 숨기기</button>
  </>;
  if (view === 'unblock') return <div className="cb-detail">
    <p>이 사람의 새 모집글을 다시 볼 수 있어요. 취소된 신청은 복구되지 않아요.</p>
    <button type="button" className="cb-primary" onClick={() =>
      save('/blocks/' + id + '/remove',{},'차단을 해제했어요.')}>차단 해제 확인</button>
    <button type="button" onClick={back}>취소</button>
  </div>;
  if (!post || (item && !['PENDING','APPROVED'].includes(item.status)))
    return <div className="cb-detail"><p>모집 상태가 바뀌었어요.</p><button type="button" onClick={back}>목록으로</button></div>;
  return <div className="cb-detail">
    <Card post={post}/>
    {view === 'apply' && <>
      <Select label="함께 공부하고 싶은 이유" value={intent} values={intents} change={setIntent}/>
      <p>글쓴이에게 내 표시 이름과 선택한 이유가 전달돼요. 승인 후 내 활동에서 상대{isTeam ? '와 팀 이름' : ' 이름'}을 확인하고 참여를 결정하세요.</p>
      <small>한 글에 한 번, 24시간에 총 6번까지 신청할 수 있어요.</small>
      <button type="button" className="cb-primary" onClick={() =>
        save(path,{action:'APPLY',intent,agree:true},'신청했어요. 승인되면 내 활동에서 마지막으로 참여를 확인하세요.')}>
        동의하고 신청 보내기</button>
    </>}
    {view === 'safety' && <>
      <button type="button" onClick={() => save(path,{action:'FLAG',reason:'HIDE'},'이 글을 내 목록에서 숨겼어요.','feed')}>
        이 글만 숨기기</button>
      {block}
      {!blocking && report}
    </>}
    {view === 'close' && <>
      <p>받은 신청과 승인도 함께 마감돼요. 이미 참여한 친구나 팀은 그대로 유지돼요.</p>
      <button type="button" className="cb-danger" onClick={() =>
        save(path,{action:'CLOSE'},'모집을 마감했어요.')}>마감 확인</button>
    </>}
    {view === 'review' && item && <>
      <h3>{item.displayName}</h3>
      <p>{intents[item.intent]}</p>
      <p>{joining(isTeam,true)}</p>
      {!approved && <button type="button" className="cb-primary" onClick={() =>
        save(path,{action:'APPROVE',agree:true},'승인했어요. 신청자가 참여를 확인하면 연결돼요.')}>동의하고 승인</button>}
      <button type="button" className="cb-danger" onClick={() =>
        save(path,{action:'DECLINE'},approved ? '승인을 취소했어요.' : '신청을 거절했어요.')}>
        {approved ? '승인 취소' : '거절하기'}</button>
      {block}
    </>}
    {view === 'join' && item && <>
      {approved ? <>
        <h3>{item.teamName && item.teamName + ' · 팀장 '}{item.displayName}</h3>
        <p>{joining(isTeam,false)}</p>
        <button type="button" className="cb-primary" onClick={() => save(path,{action:'JOIN',agree:true},
          isTeam ? '스터디 팀에 참여했어요.' : '친구가 됐어요.', 'mine',post.kind)}>
          {isTeam ? '스터디 팀 참여하기' : '친구 맺기'}</button>
      </> : <p>글쓴이의 승인을 기다리고 있어요. 승인 후 마지막으로 참여를 확인해 주세요.</p>}
      <small>취소하면 이 글에 다시 신청할 수 없어요.</small>
      <button type="button" className="cb-danger" onClick={() => save(path,{action:'WITHDRAW'},'신청을 취소했어요.')}>
        신청 취소</button>
      <details><summary>글쓴이 차단·신고</summary><div className="cb-stack">{block}{!blocking && report}</div></details>
    </>}
    <button type="button" className="cb-back" onClick={back}>돌아가기</button>
  </div>;
}
