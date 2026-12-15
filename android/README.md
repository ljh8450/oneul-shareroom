# Android 검증 빌드

Android 앱은 Trusted Web Activity로 오늘 화면을 연다. Chrome 프로필의 Google 로그인 세션을 사용하고, 기기 알림은 같은 계정의 Web Push 구독을 Android에 위임한다. 최소 Android 7.0, 검증 대상 SDK는 35다.

## APK 만들기

JDK 21, Gradle 8.7, Android SDK 35를 설치한 환경에서 이 디렉터리의 `gradle assembleDebug`를 실행한다. 결과는 `build/outputs/apk/debug/ShareroomAndroid-debug.apk`다. 기본 호스트는 `oneul-shareroom.onrender.com`이다. 다른 HTTPS 검증 서버는 `gradle -PappHost=검증호스트 assembleDebug`로 지정한다.

## 앱 아이콘과 업데이트

0.4부터 홈 화면에 [오늘, 공유함 로고](../docs/brand/README.md)를 쓴다. Android 7에는 화면 밀도별 원형 PNG를 제공한다. Android 8부터는 런처가 배경과 앞면을 기기의 아이콘 모양에 맞춰 표시한다. Android 13 이상에서 지원하는 테마 아이콘은 두 장의 종이 사이에 여백을 둔 단색 벡터를 사용한다. 알림은 기존 `notification_icon`을 사용한다.

기존 검증용 앱이 설치돼 있다면 서명이 같은지 확인한 후 `adb install -r build/outputs/apk/debug/ShareroomAndroid-debug.apk`로 업데이트한다. 서명이 다르면 기존 앱을 지우지 말고 빌드에 사용한 서명을 확인한다. 앱 목록에서 아이콘과 이름을 확인한 뒤 눌러 오늘 화면이 열리는지 확인한다.

## HTTPS 검증 환경

- 서버에 이 브랜치를 적용하고 `SHAREROOM_PUBLIC_ORIGIN`을 APK가 여는 HTTPS 원점으로 맞춘다.
- SDK의 `apksigner verify --print-certs`로 설치할 APK의 서명 인증서 SHA-256을 확인한다. 서버의 `SHAREROOM_ANDROID_CERT_SHA256`에는 두 자리 16진수를 콜론으로 구분한 값을 설정한다. 서버가 `/.well-known/assetlinks.json`에 해당 인증서를 제공하면 Android 앱과 브라우저가 HTTPS 원점의 소유 관계를 확인할 수 있다.
- 서버의 `shareroom.push.worker.enabled=true`와 기존 VAPID 공개키·개인키·연락처를 설정한다. 첫 화면의 **알림 받기**를 눌러 권한을 허용하면 현재 계정의 기기가 등록된다. 나중에는 **알림 설정 → 이 기기 알림 켜기**에서도 등록할 수 있다. 등록 후, 오늘 화면의 시각이 있는 항목에서 개인 알림을 켠다. Google 자격 증명과 VAPID 개인키는 서버에 둔다.

실기기에서는 앱을 백그라운드로 보낸 뒤 도착한 알림을 눌러 항목 제목과 시각을 확인한다. 로그아웃·다른 계정, 항목 삭제, 기기 해제, OS 알림 거부 후 복구를 같은 빌드에서 확인한다.

## 회차에서 앱 화면 공유

Android 14 이상에서 서명된 Android 앱으로 회차를 열고 **통화 입장 → 앱 화면 공유 시작 → 공유할 앱 선택**을 누른다. 시스템 선택기에서 **앱 하나 공유**를 고르고 보여줄 앱을 선택한다. 같은 회차 참가자는 **공유 화면 보기**로 영상을 확인할 수 있다. 설치 PWA와 일반 Android Chrome에서는 상대 화면을 볼 수 있고 회차 자료를 발표할 수 있다.

시스템 공유 표시나 앱의 알림에서 **공유 중지**를 누르면 회차의 발표자 자리를 놓는다. 회차에서 나가거나 참가 권한을 잃으면 송출도 종료된다. 연결이 끊겼을 때는 앱의 회차로 돌아와 **통화 입장**을 누른 뒤 앱 선택과 동의를 다시 진행한다. 화면 공유와 마이크는 각각 켜고 끌 수 있다.
