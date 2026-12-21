import { useMobileViews } from '../../shared/ui/useMobileViews';
import { MobileIcon } from '../../MobileIcon';
import { useEffect, useRef, useState } from 'react';
import { androidApp, appleMobile, appleNeedsInstall, type useDevicePush } from './devicePush';
import { activePushWorker, installApp, useInstallState } from '../../pwa';
import { teamPath } from '../../teamEntry';
import { listTeams } from '../team/teamApi';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import { readTeamJson } from '../../shared/api/http';
import { SeoulDate } from '../../shared/ui/SeoulDate';
import './notifications.css';

const deviceText = {
  checking: '기기 알림을 확인하고 있어요.',
  registered: '이 기기에서 알림을 받을 수 있어요.',
  off: '이 기기에 알림이 등록되지 않았어요.',
  denied: appleMobile
    ? '알림이 차단됐어요. 설정 → 알림에서 홈 화면 앱의 알림을 허용한 뒤 ‘다시 확인’을 누르세요.'
    : '알림이 차단됐어요. Android 앱 알림 또는 브라우저 사이트 설정에서 허용한 뒤 다시 확인해 주세요.',
  unsupported: appleNeedsInstall ? 'iPhone·iPad에서는 홈 화면에 앱을 추가한 뒤 알림을 켤 수 있어요.'
    : appleMobile ? '이 환경에서는 알림을 받을 수 없어요. iOS·iPadOS 16.4 이상과 보안 연결을 확인해 주세요.'
    : '이 환경에서는 알림을 받을 수 없어요. 지원 브라우저나 홈 화면에 설치한 앱에서 열어 주세요.',
  unavailable: '기기 알림 상태를 확인하지 못했어요.',
};

function AppleInstallSteps() {
  return <div className="apple-install">
    <strong>iOS·iPadOS 16.4 이상</strong>
    <ol>
      <li>Safari에서 공유 → <b>홈 화면에 추가</b>를 선택하세요.</li>
      <li>‘웹 앱으로 열기’가 보이면 켜고 추가를 누르세요.</li>
      <li>홈 화면의 <b>오늘, 공유함</b> 아이콘으로 다시 열고 알림 설정에서 이 기기 알림을 켜세요.</li>
    </ol>
    <details><summary>홈 화면에 추가가 안 보여요</summary>
      공유 목록 아래의 동작 편집에서 ‘홈 화면에 추가’를 목록에 넣으세요.</details>
  </div>;
}

function TestDisplay({ disabled }: { disabled: boolean }) {
  const [result, setResult] = useState<'idle' | 'sending' | 'sent' | 'failed'>('idle');
  async function test() {
    setResult('sending');
    try {
      const worker = await activePushWorker();
      await worker.showNotification('오늘, 공유함', {
        body: '이 기기의 알림 표시를 확인했어요.', tag: 'local-display-test',
        icon: '/icons/icon-192.png?v=2', data: { url: '/notifications' },
      });
      setResult('sent');
    } catch { setResult('failed'); }
  }
  return <div className="push-test">
    <button type="button" className="team-secondary" disabled={disabled || result === 'sending'}
      onClick={() => void test()}>알림 표시 테스트</button>
    {result === 'failed' ? <p role="alert" className="team-error">표시 요청에 실패했어요. 기기 권한을 확인하고 다시 시도해 주세요.</p>
      : result === 'sent' ? <p role="status">표시를 요청했어요. 보이지 않으면 알림 센터와 집중 모드를 확인해 주세요.</p>
        : <p>이 기기에만 예시를 띄워요. 서버 발송은 별도로 확인해야 해요.</p>}
  </div>;
}

type Upcoming = { id: string; title: string; enabled: boolean; status: string; remindAt: string | null;
  targetType: 'PERSONAL_EVENT' | 'ROUTINE_ENTRY' | 'TASK' };
const kinds = { PERSONAL_EVENT: '약속', ROUTINE_ENTRY: '루틴', TASK: '할 일' };
const reminders = (signal: AbortSignal) => readTeamJson<{ items: Upcoming[] }>('/api/planner/reminders', signal);

function AlertSources({ active, checkSession }: { active: boolean; checkSession: () => void }) {
  const personal = useTeamQuery(reminders, active, checkSession);
  const teams = useTeamQuery(listTeams, active, checkSession);
  const [more, setMore] = useState(false);
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (!active) return;
    const timer = window.setInterval(() => setNow(Date.now()), 30000);
    return () => clearInterval(timer);
  }, [active]);
  const next = personal.result.kind === 'ready' ? personal.result.data.items?.filter(item => item.enabled &&
    item.status === 'PENDING' && item.remindAt && Date.parse(item.remindAt) > now) ?? [] : [];
  const directory = teams.result.kind === 'ready' ? teams.result.data.items ?? [] : [];
  return <div className="alert-sources">
    <section className="team-card">
      <h2>예정된 개인 알림</h2>
      <p>약속·할 일·루틴에서 시각을 정하세요. 예약을 열면 변경하거나 10분 미룰 수 있어요.</p>
      {personal.result.kind === 'error' ? <button className="team-text-button" onClick={personal.reload}>개인 알림 다시 불러오기</button>
        : personal.loading ? <p>예약을 확인하고 있어요.</p> : next.length ? <>
          {next.slice(0, more ? undefined : 3).map(item => <a className="alert-link" href={'/personal-reminders/' + item.id} key={item.id}>
            <span><strong>{item.title || kinds[item.targetType]}</strong>
              <small>{kinds[item.targetType]} · <SeoulDate value={item.remindAt!} /></small></span>
            <span aria-hidden="true">›</span></a>)}
          {next.length > 3 && <button className="team-text-button" aria-expanded={more}
            onClick={() => setMore(!more)}>{more ? '접기' : '예약 더 보기'}</button>}
        </> : <p>예약된 개인 알림이 없어요.</p>}
      <a className="team-text-link" href="/today">오늘 일정 열기</a>
    </section>
    <section className="team-card">
      <h2>모임 알림</h2>
      <p>시작 10분 전 알림은 회차에서 켜세요. 일정 변경·취소와 준비 안내는 팀별로 선택할 수 있어요.</p>
      {teams.result.kind === 'error' ? <button className="team-text-button" onClick={teams.reload}>팀 다시 불러오기</button>
        : directory.map(t => <a className="alert-link" key={t.id} href={teamPath(t.id) + '#team-reminders'}>
          <strong>{t.name}</strong><span>팀 알림 설정 ›</span></a>)}
      <a className="team-text-link" href="/teams">내 팀과 회차 열기</a>
    </section>
  </div>;
}

export function NotificationSettings({ device, active, checkSession, reminderReturn }: {
  device: ReturnType<typeof useDevicePush>; active: boolean; checkSession: () => void; reminderReturn?: string;
}) {
  const installation = useInstallState();
  const [installError, setInstallError] = useState(false);
  const heading = useRef<HTMLHeadingElement>(null);
  const installHeading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    if (active) heading.current?.focus();
  }, [active]);
  const registered = device.state === 'registered';
  const canEnable = device.state === 'off';
  const canCheck = device.state === 'denied' || (device.state === 'unsupported' && !appleNeedsInstall) || device.state === 'unavailable';
  const views = useMobileViews('기기 알림');
  return <div className="notification-settings">
    <div className="team-page-heading"><h1 ref={heading} tabIndex={-1}>알림 설정</h1></div>
    {views.navigation('설정 보기', ['기기 알림', '앱 설치'])}
    <div {...views.panel('기기 알림')} className="device-settings">
    <section className="team-card device-status" aria-labelledby="device-notification-title" aria-busy={device.busy}>
      <h2 id="device-notification-title"><MobileIcon name="phone" />이 기기의 알림</h2>
      <p role="status" className="push-status" data-state={device.state}>{device.busy ? '기기 알림을 변경하고 있어요.' : deviceText[device.state]}</p>
      {appleNeedsInstall && <AppleInstallSteps />}
      {device.error != null && <p className="team-message team-error" role="alert">
        기기 알림 설정을 완료하지 못했어요. 연결을 확인하고 다시 시도해 주세요.
      </p>}
      <div className="team-actions">
        {(canEnable || registered || canCheck) && <button className={canEnable ? 'team-primary' : 'team-secondary'}
          type="button" aria-disabled={device.busy} onClick={() => {
            if (device.busy) return;
            if (registered) device.disable();
            else if (canEnable) device.enable();
            else device.reload();
          }}>
          {registered ? '이 기기 알림 끄기' : canEnable ? '이 기기 알림 켜기' : '다시 확인'}
        </button>}
        {!registered && device.canDisable && (canCheck || device.error != null)
          && <button className="team-secondary" type="button" disabled={device.busy} onClick={device.disable}>
            기기 등록 해제
          </button>}
      </div>
      {reminderReturn && !device.busy && <a className="team-text-link" href={reminderReturn}>개인 알림으로 돌아가기</a>}
      {registered && <TestDisplay disabled={device.busy} />}
      <p className="team-meta">친구 요청·수락, 채팅, 응원과 팀 공지를 알려 드려요. 대화 본문은 잠금 화면에 표시하지 않아요.</p>
      {!registered && <p className="team-meta">기기 알림을 꺼도 알림함은 계속 사용할 수 있어요.</p>}
    </section>
    <AlertSources {...{ active, checkSession }} />
    </div>
    <section {...views.panel('앱 설치')} className="team-card" aria-labelledby="app-install-title">
      <h2 id="app-install-title" ref={installHeading} tabIndex={-1}><MobileIcon name="download" />앱 설치</h2>
      {androidApp || installation === 'installed' ? <p role="status">앱이 설치됐어요.</p>
        : installation === 'available' ? <button className="team-secondary" type="button" onClick={() => {
          setInstallError(false);
          void installApp().catch(() => setInstallError(true)).finally(() => installHeading.current?.focus());
        }}>앱 설치하기</button>
          : appleMobile ? <AppleInstallSteps /> : <p>브라우저 메뉴에서 앱 설치 또는 홈 화면에 추가를 선택하세요.</p>}
      {installError && <p className="team-message team-error" role="alert">
        설치 창을 열지 못했어요. 브라우저 메뉴에서 설치할 수 있어요.
      </p>}
    </section>
  </div>;
}
