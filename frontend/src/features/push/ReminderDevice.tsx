import { appleNeedsInstall, type DeviceKind } from './devicePush';
import { notificationsPath } from '../../teamEntry';

export function ReminderDevice({ device, settingsLink }: { device: DeviceKind; settingsLink?: string | false }) {
  const message = {
    checking: '이 기기의 알림을 확인하고 있어요.',
    registered: '이 기기 알림 켜짐',
    off: '이 기기 알림 꺼짐',
    denied: '이 기기에서 알림이 차단됐어요.',
    unsupported: appleNeedsInstall ? '홈 화면에 추가한 앱에서 알림을 켜세요.' : '이 환경은 기기 알림을 지원하지 않아요.',
    unavailable: '이 기기의 알림을 확인하지 못했어요.',
  }[device];
  const gap = device !== 'registered' && device !== 'checking';
  return <div className="reminder-device" data-gap={gap}>
    <span>{message}</span>
    {settingsLink !== false && (gap || settingsLink) && <a className="team-text-link" href={notificationsPath}>{settingsLink ?? '알림 설정'}</a>}
  </div>;
}
