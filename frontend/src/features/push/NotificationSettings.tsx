import { useMobileViews } from '../../shared/ui/useMobileViews';
import { MobileIcon } from '../../MobileIcon';
import { useEffect, useRef, useState } from 'react';
import { androidApp, appleMobile, type useDevicePush } from './devicePush';
import { installApp, useInstallState } from '../../pwa';
import './notifications.css';

const deviceText = {
  checking: '기기 알림을 확인하고 있어요.',
  registered: '이 기기에서 알림을 받을 수 있어요.',
  off: '이 기기에 알림이 등록되지 않았어요.',
  denied: appleMobile
    ? '알림이 차단됐어요. 설정 → 알림에서 홈 화면 앱의 알림을 허용한 뒤 ‘다시 확인’을 누르세요.'
    : '알림이 차단됐어요. Android 앱 알림 또는 브라우저 사이트 설정에서 허용한 뒤 다시 확인해 주세요.',
  unsupported: '이 환경에서는 알림을 받을 수 없어요. 지원 브라우저나 홈 화면에 설치한 앱에서 열어 주세요.',
  unavailable: '기기 알림 상태를 확인하지 못했어요.',
};

export function NotificationSettings({ device, active }: { device: ReturnType<typeof useDevicePush>; active: boolean }) {
  const installation = useInstallState();
  const [installError, setInstallError] = useState(false);
  const heading = useRef<HTMLHeadingElement>(null);
  const installHeading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    if (active) heading.current?.focus();
  }, [active]);
  const registered = device.state === 'registered';
  const canEnable = device.state === 'off';
  const canCheck = device.state === 'denied' || device.state === 'unsupported' || device.state === 'unavailable';
  const views = useMobileViews('기기 알림');
  return <div className="notification-settings">
    <div className="team-page-heading"><h1 ref={heading} tabIndex={-1}>알림 설정</h1></div>
    {views.navigation('설정 보기', ['기기 알림', '앱 설치'])}
    <section {...views.panel('기기 알림')} className="team-card" aria-labelledby="device-notification-title" aria-busy={device.busy}>
      <h2 id="device-notification-title"><MobileIcon name="phone" />이 기기의 알림</h2>
      <p className="team-meta">일정과 공지, 응원과 채팅 알림을 받아요. 잠금 화면에는 대화 내용이 표시되지 않아요.</p>
      <p role="status">{device.busy ? '기기 알림을 변경하고 있어요.' : deviceText[device.state]}</p>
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
          && <button className="team-secondary" type="button" aria-disabled={device.busy} onClick={device.disable}>
            기기 등록 해제
          </button>}
      </div>
    </section>
    <section {...views.panel('앱 설치')} className="team-card" aria-labelledby="app-install-title">
      <h2 id="app-install-title" ref={installHeading} tabIndex={-1}><MobileIcon name="download" />앱 설치</h2>
      {androidApp || installation === 'installed' ? <p role="status">앱이 설치됐어요.</p>
        : installation === 'available' ? <button className="team-secondary" type="button" onClick={() => {
          setInstallError(false);
          void installApp().catch(() => setInstallError(true)).finally(() => installHeading.current?.focus());
        }}>앱 설치하기</button>
          : <p>브라우저 메뉴에서 앱 설치 또는 홈 화면에 추가를 선택하세요. iPhone·iPad에서는 공유 메뉴에서 홈 화면에 추가할 수 있어요.</p>}
      {installError && <p className="team-message team-error" role="alert">
        설치 창을 열지 못했어요. 브라우저 메뉴에서 설치할 수 있어요.
      </p>}
    </section>
  </div>;
}
