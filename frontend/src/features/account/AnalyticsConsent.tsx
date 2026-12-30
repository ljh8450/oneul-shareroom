import { useEffect, useRef, useState } from 'react';
import './analyticsConsent.css';

const preference = 'sr_analytics_v1';
const openSettings = 'app-analytics-settings';

function readChoice() {
  try {
    return document.cookie.split('; ').find(item => item.startsWith(preference + '='))?.split('=')[1];
  } catch { return undefined; }
}

function protectedMode() {
  return navigator.doNotTrack === '1' || (navigator as Navigator & { globalPrivacyControl?: boolean }).globalPrivacyControl === true;
}

export function AnalyticsSettings() {
  return <button type="button" className="analytics-settings" aria-haspopup="dialog"
    onClick={() => window.dispatchEvent(new Event(openSettings))}>분석 쿠키 설정</button>;
}

export function AnalyticsConsent({ signedIn }: { signedIn: boolean }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [choice, setChoice] = useState(readChoice);
  const [error, setError] = useState('');
  const blocked = protectedMode();
  useEffect(() => {
    const panel = dialog.current!;
    function open() {
      setChoice(readChoice());
      setError('');
      panel.showModal();
    }
    // Keep login, invitation and demo links usable while consent is undecided.
    // The login screen still exposes settings. Until an opt-in, analytics stay off.
    if (!signedIn) panel.close();
    else if (!protectedMode() && !['yes','no'].includes(readChoice() ?? '')) open();
    window.addEventListener(openSettings, open);
    return () => window.removeEventListener(openSettings, open);
  }, [signedIn]);

  function select(value: 'yes' | 'no') {
    if (value === 'yes' && protectedMode()) return;
    try {
      document.cookie = preference + '=' + value + '; Path=/; Max-Age=2592000; SameSite=Lax; Secure';
      if (readChoice() !== value) throw Error();
    } catch {
      setError('선택을 저장하지 못했어요. 브라우저의 쿠키 설정을 확인해 주세요.');
      return;
    }
    setChoice(value);
    dialog.current?.close();
    if (value === 'no') {
      // Trigger server cleanup of the HttpOnly visitor ID and pending attribution.
      void fetch('/cookies.html', { cache:'no-store', keepalive:true }).catch(() => {});
    } else if (!signedIn && ['/', '/today', '/invite'].includes(location.pathname)) {
      // Only the new, consented document request may start a visit.
      location.reload();
    }
  }

  return <dialog ref={dialog} className="app-consent" aria-labelledby="analytics-heading">
    <button type="button" className="consent-close" aria-label="닫기" onClick={() => dialog.current?.close()}>×</button>
    <strong>앱 이용 통계 · 선택 사항</strong>
    <h2 id="analytics-heading">분석 쿠키를 허용할까요?</h2>
    <p>방문부터 가입, 재방문까지 살펴보고 플래너를 개선하는 데 써요. 일정과 메모 내용은 수집하지 않아요.</p>
    <ul>
      <li>방문자 쿠키와 해시, 유입 경로는 최대 30일</li>
      <li>활동 날짜와 계정 번호는 최대 30일</li>
      <li>가입 경로와 계정 번호는 최대 59일</li>
    </ul>
    <p>선택은 이 브라우저에 30일간 저장해요. 로그인 화면이나 프로필의 ‘내 데이터’에서 언제든 변경할 수 있어요.</p>
    <div className="consent-actions">
      <button type="button" disabled={blocked || choice === 'yes'} onClick={() => select('yes')}>허용</button>
      <button type="button" disabled={choice === 'no'} onClick={() => select('no')}>{choice === 'yes' ? '허용 철회' : '거절'}</button>
    </div>
    <small role="status">{error || (blocked ? '브라우저의 추적 방지 설정으로 꺼져 있어요.' :
      choice === 'yes' ? '현재 허용 중이에요.' : choice === 'no' ? '현재 거절한 상태예요.' : '거절해도 로그인과 모든 기능을 이용할 수 있어요.')}</small>
  </dialog>;
}
