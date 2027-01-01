import { hasAndroidScreen, observeAndroidScreen } from './androidScreen';
import { teamApiPath } from '../../team/teamApi';
import { ChatButton } from '../../chat/Chat';
import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import type { TeamMember } from '../../team/teamApi';
import { canShareScreen, emptyCall, MeetingCall } from './meetingCall';
import type { Source } from './meetingMediaSession';
import { CallGallery, Playback } from './CallGallery';

export function MeetingCallPanel(props: {
  accountId: string; verified: boolean; checkSession: () => void;
} & ({ instant?: false; openChat: () => void; teamId: string; meetingId: string; members: TeamMember[] }
    | { instant: true; room: string; title: string; peerName: (id: string) => string })) {
  const { accountId, verified, checkSession } = props;
  const room = props.instant ? props.room : teamApiPath(props.teamId) + '/meetings/' + encodeURIComponent(props.meetingId);
  const title = props.instant ? props.title : '회차 통화';
  const session = useRef<MeetingCall | null>(null);
  const [view, setView] = useState(emptyCall);
  const [effect, setEffect] = useState<File | 'blur'>();
  const [joining, setJoining] = useState(false);
  const [notice, setNotice] = useState('');
  useEffect(() => () => {
    const current = session.current;
    session.current = null;
    current?.close();
  }, []);

  function enter() {
    if (session.current) return;
    if (!window.isSecureContext || !window.RTCPeerConnection) {
      setNotice('HTTPS 주소에서 WebRTC를 지원하는 브라우저로 열어 주세요.'); return;
    }
    const current = new MeetingCall(room, accountId, state => {
      if (session.current === current) { setView(state); setJoining(false); }
    }, (message, accessChanged) => {
      if (session.current === current) {
        session.current = null;
        setView(emptyCall()); setJoining(false); setNotice(message);
        if (accessChanged) checkSession();
      }
    });
    session.current = current;
    setNotice(''); setJoining(true);
    void current.join();
  }

  const names = props.instant ? props.peerName : (id: string) => props.members.find(m => m.membershipId === id)?.displayName ?? '팀 멤버';
  const androidScreen = useSyncExternalStore(observeAndroidScreen, hasAndroidScreen);
  const captureAvailable = canShareScreen();
  const presenters = view.peers.filter(peer => peer.screen);
  const screenLimit = presenters.some(p => p.membershipId === view.selfMembershipId)
    ? '다른 기기에서 내 화면을 공유 중이에요. 그 기기에서 먼저 중지해 주세요.'
    : presenters.length >= 3 ? '3명이 화면을 공유 중이에요. 한 명이 중지하면 새로 공유할 수 있어요.' : '';
  const button = (source: Source, off: string, on: string) => <button type="button" className="team-secondary"
    disabled={view.busy.includes(source) || (source === 'screen' && !view.local.screen && !!screenLimit)}
    aria-pressed={!!view.local[source]} onClick={() => void session.current?.toggle(source, source === 'camera' ? effect : undefined)}>{view.local[source] ? on : off}</button>;

  const panel = useRef<HTMLElement>(null);
  return <section ref={panel} className="meeting-summary-block meeting-call" data-call-active={view.joined || joining || undefined} aria-label={title}>
    <div className="call-chat-heading">
      <h3>{title}</h3>
      {!props.instant && <ChatButton label="통화 채팅 열기" open={() => {
        props.openChat();
        if (matchMedia('(min-width:1024px)').matches) {
          requestAnimationFrame(() => panel.current?.scrollIntoView({ block:'center' }));
        }
      }}/> }
    </div>
    {!view.joined && !captureAvailable && <p className="team-meta">
      이 브라우저에서는 내 화면을 공유할 수 없어요. 통화에 입장하면 상대가 공유하는 화면을 볼 수 있어요.
      {!props.instant && verified && <> <a className="team-text-link" href="#meeting-presentation">회차 자료 발표로 이동</a></>}
    </p>}
    {!view.joined ? <>
      <p className="team-meta">{captureAvailable ? '입장 후 마이크, 카메라, 화면 공유를 각각 켤 수 있어요.' : '입장 후 마이크와 카메라를 각각 켤 수 있어요.'}</p>
      <button type="button" className="team-primary" disabled={joining || !verified} onClick={enter}>{joining ? '입장 중…' : props.instant ? title + ' 참여' : '통화 입장'}</button>
    </> : <>
      <details className="call-effects">
        <summary>카메라 배경 · {effect === 'blur' ? '흐리게' : effect ? '사진' : '원본'}</summary>
        <p>카메라를 끄고 배경을 고른 뒤 다시 켜세요. 첫 사용 시 약 6MB를 받습니다. 기기에서 처리하며 윤곽에 배경이 보일 수 있어요.</p>
        <fieldset disabled={!!view.local.camera || view.busy.includes('camera')}>
          <button type="button" aria-pressed={!effect} onClick={()=>setEffect(undefined)}>원본</button>
          <button type="button" aria-pressed={effect==='blur'} onClick={()=>setEffect('blur')}>흐리게</button>
          <label>사진 선택 · 최대 8MB<input type="file" accept="image/jpeg,image/png,image/webp" onChange={e=>{
            const file = e.target.files?.[0];
            if (file) setEffect(file);
            e.target.value='';
          }}/></label>
        </fieldset>
      </details>
      <div className="team-actions call-controls">
        {button('microphone', '마이크 켜기', '마이크 끄기')}
        {button('camera', '카메라 켜기', '카메라 끄기')}
        {view.chooseApp ? <>
          <a className="team-primary" href={view.chooseApp}>공유할 앱 선택</a>
          <button type="button" className="team-secondary" onClick={() => void session.current?.toggle('screen')}>공유 취소</button>
        </> : captureAvailable && button('screen', androidScreen ? '앱 화면 공유 시작' : '화면 공유 시작', '화면 공유 중지')}
        <button type="button" className="team-secondary call-leave" onClick={() => session.current?.close('통화에서 나왔어요.')}>통화 나가기</button>
      </div>
      {view.chooseApp && <p className="team-meta">시스템 선택기에서 ‘앱 하나 공유’를 선택하세요. 다른 앱에서는 화면 공유 알림에서 공유를 중지할 수 있어요.</p>}
      <p className="team-meta call-summary">참가자 {view.peers.length + 1}명 · {view.local.microphone ? '내 음성 전송 중' : '내 음소거 · 상대 음성은 들려요'} · 내 카메라 {view.local.camera ? '켜짐' : '꺼짐'}</p>
      {screenLimit && captureAvailable && !view.local.screen && <p className="team-meta">{screenLimit}</p>}
      {view.message && <p role="status" className="team-message">{view.message}</p>}
      <CallGallery view={view} names={names} stopSharing={() => void session.current?.toggle('screen')} />
      <div className="call-participants">
        {view.peers.map(peer => <div key={peer.id}>
          <p>{names(peer.membershipId)} · {peer.connection === 'connected' ? (peer.microphone ? '마이크 켜짐' : '마이크 꺼짐')
            : peer.connection === 'closed' ? '연결 종료 · 재입장 대기' : '연결 중'}</p>
          {peer.microphone && peer.streams.microphone && <Playback stream={peer.streams.microphone} sound label={names(peer.membershipId) + ' 음성'} />}
        </div>)}
      </div>
      <small>통화 나가기를 누르면 나만 퇴장하고 다른 참여자는 계속 통화할 수 있어요.</small>
      {!props.instant && verified && <p className="team-meta">
        {!captureAvailable && !presenters.length && '이 브라우저에서는 상대가 공유한 화면만 볼 수 있어요. '}
        팀에 올린 발표 자료는 <a className="team-text-link" href="#meeting-presentation">회차 자료 발표로 이동</a>에서 확인하세요.
      </p>}
    </>}
    {notice && <p role="status" className="team-message">{notice}</p>}
  </section>;
}
