# Android 검증 빌드

Android 앱은 Trusted Web Activity로 오늘 화면을 연다. Chrome 프로필의 Google 로그인 세션을 사용하고, 기기 알림은 같은 계정의 Web Push 구독을 Android에 위임한다. 최소 Android 7.0, 검증 대상 SDK는 35다.

## APK 만들기

JDK 21, Gradle 8.7, Android SDK 35를 설치한 환경에서 이 디렉터리의 `gradle assembleDebug`를 실행한다. 결과는 `build/outputs/apk/debug/ShareroomAndroid-debug.apk`다. 기본 호스트는 `oneul-shareroom-pilot.onrender.com`이다. 다른 HTTPS 검증 서버는 `gradle -PappHost=검증호스트 assembleDebug`로 지정한다.

## HTTPS 검증 환경

- 서버에 이 브랜치를 적용하고 `SHAREROOM_PUBLIC_ORIGIN`을 APK가 여는 HTTPS 원점으로 맞춘다. 기존 Google OAuth 클라이언트에 `/api/calendar/oauth/callback`의 전체 HTTPS URI를 추가하고 Google Calendar API를 활성화한다. 앱 로그인과 캘린더 읽기 동의는 각각 진행한다.
- `SHAREROOM_CALENDAR_KEY`에는 암호학적 난수 32바이트를 표준 Base64로 인코딩한 값을 설정한다. 저장한 일정 연결을 다시 읽으려면 배포를 갱신할 때도 같은 키를 사용한다.
- SDK의 `apksigner verify --print-certs`로 설치할 APK의 서명 인증서 SHA-256을 확인한다. 서버의 `SHAREROOM_ANDROID_CERT_SHA256`에는 두 자리 16진수를 콜론으로 구분한 값을 설정한다. 서버가 `/.well-known/assetlinks.json`에 해당 인증서를 제공하면 Android 앱과 브라우저가 HTTPS 원점의 소유 관계를 확인할 수 있다.
- 서버의 `shareroom.push.worker.enabled=true`와 기존 VAPID 공개키·개인키·연락처를 설정한다. 앱 내 **알림 설정 → 이 기기 알림 켜기**를 눌러 Android 권한을 허용하고, 오늘 화면의 시각이 있는 항목에서 개인 알림을 켠다. Google 자격 증명과 VAPID 개인키는 서버에 둔다.

실기기에서는 앱을 백그라운드로 보낸 뒤 도착한 알림을 눌러 항목 제목과 시각을 확인한다. 로그아웃·다른 계정, 항목 삭제, 기기 해제, OS 알림 거부 후 복구를 같은 빌드에서 확인한다.
