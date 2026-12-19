# 팀 사용성 제보 11건 검토

2026-12-19 · 기준 코드 `d586fae` · 검토 브랜치 `feat/team-experience`

[추가 리뷰 및 이슈별 실기기 검증표](mobile-review.md)

실제 운영 데이터와 계정은 사용하지 않았다. 아래의 통과는 로컬에서 관찰한 범위에 해당한다. 실제 기기와 운영 확인이 남아 있어 인수와 배포는 보류한다.

## 이슈별 검증

### 180 통화 음소거와 퇴장

[이슈 #180](https://github.com/ljh8450/oneul-shareroom/issues/180) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/b0e2bee) · 격리 DB 및 Chrome 통합 검증

음소거할 때 내 오디오 트랙 전송만 끄고 상태 갱신이 잠시 실패하면 다시 동기화한다. 빨간 ‘통화 나가기’ 버튼은 나만 퇴장한다.

- **통과**  두 계정의 WebRTC 통화에서 한쪽 마이크를 끄고 503 응답을 주입했다. 반대쪽에서 오는 오디오 패킷 증가, 다시 켜기, 퇴장 후 장치 해제와 재입장을 확인했다.
- **미실행**  실제 폰 두 대로 음소거를 반복하며 상대 말소리가 들리는지, 퇴장하면 녹음 표시가 사라지는지 확인한다.

### 181 iPhone 앱 복귀 시 세션 재확인

[이슈 #181](https://github.com/ljh8450/oneul-shareroom/issues/181) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/9efeb51) · Chrome 모바일 모의 검증

잠시 앱을 떠났다가 돌아올 때 세션 조회가 일시적으로 실패하면 재확인하고 온라인 복귀 시 다시 연결한다. 재확인 중 조작을 막고 만료가 확인되면 로그인으로 이동한다.

- **통과**  Chrome에서 iPhone·Android 환경을 모의해 복귀 직후 503 또는 401 다음 정상 응답 시 같은 팀 화면을 유지하고 연속 401이면 로그인 화면으로 전환하는지 확인했다.
- **미실행**  iPhone Safari와 홈 화면 앱에서 각각 잠시 다른 앱을 사용하고 돌아와 계정과 화면을 확인한다. 실제 제보의 원인은 아직 특정하지 못했다.

### 182 팀 일정 필수값과 시작 시각

[이슈 #182](https://github.com/ljh8450/oneul-shareroom/issues/182) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/a28842f) · 격리 DB 및 Chrome 통합 검증

회차 제목과 준비 항목의 필수 여부를 표시한다. 시간 미정, 지금 시작, 서울 기준 예약을 지원하고 지금 시작은 저장 시 서버 시각으로 정한다.

- **통과**  회차를 지금 시작으로 등록하고 미정으로 변경한 후 다시 확정했다. 미정으로 바꿔도 제목을 유지하고 같은 회차 ID로 저장하는지 확인했다.
- **미실행**  실기기에서 예약과 미정의 목록·상세 표시, 미정에서 확정 후 알림 예약 여부를 확인한다.

### 183 팀과 친구 1:1 즉시 통화

[이슈 #183](https://github.com/ljh8450/oneul-shareroom/issues/183) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/1362347) · 격리 DB 및 Chrome 통합 검증

팀 화면과 수락된 친구의 채팅에 통화 입구를 추가했다. 양쪽이 같은 통화에 참여하는 방식으로, 자동 벨소리나 일정 생성은 없다.

- **통과**  빈 팀과 수락된 친구 사이 양방향 음성, 통화 후 빈 회차 목록, 외부인·수락 전·친구 삭제 후 접근 거부를 확인했다.
- **미실행**  서로 다른 통신망의 실제 계정으로 팀과 친구 통화에 입장하고 나가기·재참여, 관계 해제 시 연결 종료를 확인한다.

### 184 PWA 설치 경로

[이슈 #184](https://github.com/ljh8450/oneul-shareroom/issues/184) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/444a5c9) · Chrome 모바일 모의 검증

로그인과 오늘 화면에 앱 설치 버튼을 추가하고 기기에 맞는 설치 방법을 보여 준다. 설치를 마치면 버튼을 숨긴다.

- **통과**  모의 iPhone에서 Safari 설치 설명, 모의 Android에서 설치 안내와 설치 창 취소·수락 후 버튼 상태를 확인했다.
- **미실행**  실제 iOS와 Android에서 홈 화면 설치, 아이콘으로 재실행과 설치 안내가 다시 뜨지 않는지 확인한다.

### 185 팀 초대 QR 코드

[이슈 #185](https://github.com/ljh8450/oneul-shareroom/issues/185) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/e57c1dc) · Chrome 모바일 모의 검증

팀장이 일회용 초대를 발급하면 QR 코드와 복사용 링크, 만료 시각을 함께 표시한다. 기존 수락·폐기 권한을 그대로 사용한다.

- **통과**  모의 발급 후 화면에 그린 QR 픽셀을 jsQR로 해독해 원본 초대 주소와 일치함을 확인했다.
- **미실행**  다른 폰 카메라로 스캔하고 로그인 후 수락한다. 같은 코드의 재사용 및 취소·만료된 코드의 수락이 차단되는지 확인한다.

### 186 받아쓰기와 문장·시각 제안

[이슈 #186](https://github.com/ljh8450/oneul-shareroom/issues/186) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/91f7cdf) · Chrome 모바일 모의 검증

일반 텍스트와 제목, 검색, 숫자, 날짜·시간 입력에 받아쓰기와 AI 검토를 추가했다. 동의 후 요청하고 사용자가 확인한 값만 입력한다. 암호·인증 및 URL 입력은 제외한다.

- **통과**  가상 마이크와 모의 AI로 동의 전 차단, 녹음 중 제출 차단, 문장 정리와 전사, 회차 시작·시간 조율 후보 제안, 취소와 자동 저장 방지를 확인했다.
- **미실행**  외부 AI가 허용된 테스트 계정으로 한국어 음성과 상대 날짜를 검토한다. 권한 거부와 한도 소진 후 수동 편집 및 기존 값 보존을 확인한다.

### 187 응원 연속 클릭 방지

[이슈 #187](https://github.com/ljh8450/oneul-shareroom/issues/187) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/c3e5922) · 격리 DB 및 Chrome 통합 검증

하루 제한을 해제하고 같은 발신자와 같은 대상의 3초 이내 연속 전송만 차단한다. 재시도 키를 유지한다.

- **통과**  같은 키로 반복 전송하면 한 번만 반영됐다. 다른 키의 즉시 재전송은 409, 3.1초 후에는 204로 같은 날짜 두 건을 확인했다.
- **미실행**  실계정 두 개로 같은 상대에게 반복 응원하고 서로 다른 대상에 대한 첫 전송, 받은 목록과 주간 합계를 확인한다.

### 188 응원과 채팅 알림

[이슈 #188](https://github.com/ljh8450/oneul-shareroom/issues/188) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/711819b) · 격리 DB 및 Chrome 통합 검증

알림함에 응원 및 친구·팀·회차 대화별 최신 건을 30일간 표시한다. 동의한 기기에 본문 없는 푸시를 보내고 발송 전에 수신 권한을 재검사한다.

- **통과**  알림함에서 응원과 친구 채팅으로 이동하고 읽음 처리, 본인 제외와 권한 회수를 확인했다. 모의 발송으로 새 메시지 묶기와 구독 해제·친구 삭제 후 차단을 검증했다.
- **미실행**  푸시를 허용한 기기에서 앱을 닫고 응원과 채팅 알림을 수신한다. 알림함에서 해당 대화를 열고 구독 해제 후 수신이 멈추는지 확인한다.

### 189 Android 도움말 노출

[이슈 #189](https://github.com/ljh8450/oneul-shareroom/issues/189) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/444a5c9) · Chrome 모바일 모의 검증

화면에 상시 표시되던 펼침식 안내를 제거했다. 프로필 및 실시간 통화에서 필요할 때만 도움말을 열 수 있다.

- **통과**  모의 Android와 iPhone에서 통화 도움말을 열고 권한 설명을 확인한 뒤 닫았다. 기존 Android 안내 문구가 화면에 남지 않았다.
- **미실행**  Android 브라우저와 설치 앱에서 통화 조작이 가려지지 않는지, 도움말을 닫고 원래 화면에서 계속할 수 있는지 확인한다.

### 190 운영 API·가입·성과 전체 기간

[이슈 #190](https://github.com/ljh8450/oneul-shareroom/issues/190) · [주요 변경](https://github.com/ljh8450/oneul-shareroom/commit/de1f75d) · 격리 DB 및 운영 화면 모의 검증

운영 탭에 전체 기간을 추가했다. 요청 수는 버전 적용 후부터 서버별 누계를 저장한다. 가입 기록과 성과는 각 수집 범위를 밝히고 고유 방문자는 최근 30일로 한정한다.

- **통과**  격리 DB에서 익명 집계와 식별자 정리 반복, 기존 기간 회귀를 검증했다. Chrome 320·360·1280px에서 전체 기간과 기존 범위를 전환했다.
- **미실행**  운영 권한으로 배포 전후의 실제 수집 시작일, 재시작 전후 합계와 기존 지표를 대조한다. 이미 삭제된 원자료와 미수집 구간은 복원되지 않는다.

## 재현 환경과 실행 순서

Windows, JDK 25, PostgreSQL 17 Testcontainers, Node 24와 Chrome을 사용했다. 통화 참여자 두 명은 모의 Google 로그인 계정이며 WebRTC는 같은 컴퓨터의 브라우저와 가상 장치로 통신했다. 휴대폰 스피커의 실제 소리와 셀룰러·TURN 경로는 별도 확인 대상이다. 화면 테스트의 iPhone과 Android는 브라우저 식별 정보와 화면 폭을 바꾼 Chrome이다.

설치된 Chrome과 Playwright Core 모듈 경로가 필요하다. 저장소 루트 PowerShell에서 실행한다. 아래 예시에서 `playwright-core`는 로컬에서 설치한 모듈을 가리킨다.

```powershell
npm --prefix frontend ci
npm --prefix frontend run build
npm --prefix scripts/openapi ci --ignore-scripts
npm --prefix scripts/openapi run check
$env:SHAREROOM_PLAYWRIGHT_MODULE = (Resolve-Path ./node_modules/playwright-core/index.mjs).Path
$env:SHAREROOM_BROWSER_OUTPUT = (New-Item -ItemType Directory -Force ./build/team-qa).FullName
node scripts/team-experience-smoke.mjs $env:SHAREROOM_PLAYWRIGHT_MODULE $env:SHAREROOM_BROWSER_OUTPUT
node scripts/performance-smoke.mjs $env:SHAREROOM_PLAYWRIGHT_MODULE $env:SHAREROOM_BROWSER_OUTPUT
$env:SHAREROOM_TEAM_BROWSER_SMOKE = (Resolve-Path scripts/team-browser-smoke.mjs).Path
$env:SHAREROOM_CHAT_REGRESSION = '1'
$env:SHAREROOM_MEDIA_SMOKE = '1'
Push-Location backend
./gradlew.bat test --rerun-tasks
Pop-Location
```

- 초기의 음소거 상태 갱신 실패 시 통화까지 종료되던 경로를 분리한 뒤 503 주입과 음성 패킷 수신을 재검증했다.
- 누적 집계에 따른 DB 조회 수 변경을 테스트에 반영했다. 익명 집계 전후에 보존 기한을 지난 개인 식별 정보가 남지 않는지 확인했다.
- 녹음이 끝나기 전에 기존 문장만 제출할 수 있는 경로를 차단하고, 회차 생성과 가능 시각 편집에서 제안 반영 및 취소를 다시 확인했다.

## 배포 전 확인할 사항

- Flyway V43~V46은 응원 제한, 즉시 통화 참가자, 상호작용 알림, 익명 집계 순서로 적용된다. 운영 DB에는 적용하지 않았다.
- 기기 푸시는 유효한 기존 알림 구독과 발송 워커 설정이 필요하다. 로그인 세션과 구독을 해제한 기기, 관계가 끝난 계정, 이미 읽은 알림을 점검한다. 푸시에는 대화 본문을 포함하지 않는다.
- API 누계는 프로세스별로 약 10초마다 저장하므로 비정상 종료 시 마지막 저장 이후 요청이 빠질 수 있다. 전체 기간이 서비스 개시 시점과 항상 같지는 않다.

## 모의 화면

화면의 이름과 통계는 합성 데이터이며 QR 주소는 테스트 전용 도메인을 사용한다.

| 팀 통화 | 친구 통화 |
| --- | --- |
| ![팀 통화](team-call.png) | ![1대1 통화](friend-call.png) |

| 일정 생성 | AI 검토 | QR 초대 |
| --- | --- | --- |
| ![시간 선택](meeting-time.png) | ![AI 검토](review-ai.png) | ![QR 초대](invite-qr.png) |

| 설치 안내 | 통화 도움말 | 운영 누계 |
| --- | --- | --- |
| ![설치](install-iphone.png) | ![Android](call-help.png) | ![API 누적](traffic-all-360.png) |
