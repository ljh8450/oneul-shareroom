import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import { installApp, useInstallState } from '../../pwa';
import { hasAndroidScreen, observeAndroidScreen } from '../meeting/live/androidScreen';
import { androidApp, appleMobile as apple } from './devicePush';

const mobile = apple || androidApp || /Android/.test(navigator.userAgent);
const seen = new Set<string>();

function firstVisit(key: string) {
  if (seen.has(key)) return false;
  try { return !localStorage.getItem(key); } catch { return true; }
}

export function MobileHelp({ accountId, meeting = false }: { accountId: string; meeting?: boolean }) {
  const install = useInstallState();
  const nativeCapture = useSyncExternalStore(observeAndroidScreen, hasAndroidScreen);
  const installed = androidApp || install === 'installed';
  const mode = androidApp ? 'Android 앱' : apple
    ? installed ? 'iPhone·iPad 홈 화면' : 'iPhone·iPad Safari'
    : installed ? 'Android 설치 앱' : 'Android 웹';
  const key = 'shareroom:mobile-help:' + accountId + ':' + mode;
  const [expanded, setExpanded] = useState(() => mobile && meeting && !location.hash && firstVisit(key));
  const [failed, setFailed] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    if (!expanded || !meeting) return;
    seen.add(key);
    try { localStorage.setItem(key, '1'); } catch { /* Keep the choice in memory. */ }
  }, [expanded, meeting, key]);

  if (!mobile) return null;
  return <section className="team-card mobile-help" aria-label="모바일 도움말">
    <button className="team-text-button" ref={trigger} type="button" aria-expanded={expanded}
      onClick={() => setExpanded(!expanded)}>{mode} 이용 안내</button>
    {expanded && <>
      <button type="button" className="team-secondary" onClick={() => {
        setExpanded(false);
        trigger.current?.focus();
      }}>{meeting ? '안내 닫고 회차 계속하기' : '안내 닫기'}</button>
      {installed ? <p>홈 화면 아이콘으로 오늘을 열고 팀에서 다음 회차와 준비를 확인하세요. 회차 알림을 누르면 해당 회차가 열려요.</p>
        : apple ? <p>설치하지 않아도 회차를 볼 수 있어요. Safari에서 공유 → 홈 화면에 추가를 선택하고 ‘웹 앱으로 열기’가 보이면 켜세요. 홈 화면 아이콘으로 열고 팀에서 해당 회차를 선택하세요.</p>
        : <>
          <p>다음에도 오늘을 바로 열려면 앱을 설치하세요. 설치하지 않아도 회차를 계속 볼 수 있어요.</p>
          {install === 'available' ? <button className="team-secondary" type="button" onClick={() => {
            setFailed(false);
            void installApp().catch(() => setFailed(true)).finally(() => trigger.current?.focus());
          }}>앱 설치하기</button> : <p>브라우저 메뉴에서 앱 설치 또는 홈 화면에 추가를 찾아보세요.</p>}
          {failed && <p role="alert">설치 창을 열 수 없어요. 브라우저 메뉴를 확인하세요.</p>}
        </>}
      <details><summary>알림과 마이크 권한 복구</summary>
        <p>{apple ? '홈 화면 앱에서 알림 설정 → 이 기기 알림 켜기를 누르세요. 차단했다면 설정 → 알림에서 앱을 허용한 뒤 ‘다시 확인’을 누르세요.' :
          androidApp ? 'Android 설정 → 앱 → 오늘, 공유함과 Chrome에서 알림을 허용하세요.' :
          'Chrome 사이트 설정과 Android의 Chrome 앱 설정에서 알림을 허용하세요.'} 돌아와 알림 설정에서 이 기기의 알림을 확인하세요.</p>
        <p>통화 입장 후 ‘마이크 켜기’를 누를 때 권한을 허용하세요. 거부했다면
          {apple ? ' 사이트 설정과 기기 개인정보 보호 설정에서 마이크를 허용한 뒤' : ' Chrome 사이트 설정과 Android의 Chrome 앱 권한에서 마이크를 허용한 뒤'} 회차로 돌아오세요. 통화가 끊겼다면 다시 입장한 뒤 ‘마이크 켜기’를 누르세요.</p>
      </details>
      <details><summary>화면 공유와 자료 발표</summary>
        <p>{nativeCapture ? '통화 입장 → 앱 화면 공유 시작 → 공유할 앱 선택에서 앱 하나를 선택하세요.' :
          '통화 입장 후 화면 공유 시작 버튼이 보이지 않으면 상대가 공유한 화면을 볼 수 있어요.'}</p>
        <p>자료 발표는 통화 없이도 볼 수 있어요. 팀장은 ‘회의 준비 문서’에서 발표 초안을 공유하고 ‘현재 발표’에서 공유본을 선택해 시작할 수 있어요.</p>
        {meeting && <a className="team-text-link" href="#meeting-presentation">현재 발표로 이동</a>}
      </details>
    </>}
  </section>;
}
