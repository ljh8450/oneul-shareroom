<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/brand/wordmark-light.svg">
    <img src="frontend/public/icons/wordmark.svg" width="248" alt="오늘, 공유함">
  </picture>
</h1>

**나의 계획부터 우리의 약속까지 오늘 하루를 함께하는 플래너**

아침 수영은 9시. 독서 모임은 저녁 8시. 그사이 발표를 준비할 25분은 언제가 좋을까요?

**오늘**을 열면 내 약속과 팀 모임이 시간순으로 보입니다. 빈 시간에 발표를 준비하고 밤에는 남은 일만 골라 내일로 옮기세요.

[오픈 베타 시작](https://oneul-shareroom.onrender.com/) | [모바일 화면](#모바일-시연) | [기술과 구조](#기술과-구조) | [로고와 소개 이미지](docs/brand/README.md)

<picture>
  <source media="(max-width: 767px)" srcset="docs/readme/day-mobile.png">
  <img src="docs/readme/day.png" alt="오전 8시에 수영과 독서 모임 일정을 확인하고 오후 3시에 25분간 발표를 준비합니다. 밤 10시에는 회고를 쓰고 다음 책 예약을 내일로 옮깁니다.">
</picture>

[크게 보기](docs/readme/day.png)　예시 데이터로 독서 모임이 있는 하루를 재현했어요.

## 로그인 없이 모바일 체험하기

이 버전의 로그인 화면에서 **로그인 없이 체험하기**를 누르거나 `/demo.html`을 열면 테스트 계정 ‘하루’로 시작해요. 휴대폰에서는 날짜 줄을 좌우로 밀어 주를 바꾸고 하단 **+**로 할 일이나 약속을 추가하세요. **알림함 → 모임 → 내 오늘에 담기**로 준비를 가져온 뒤, 준비 제목을 눌러 25분 집중을 시작해 보세요. 체험에서는 시간을 건너뛸 수 있어요.

예시 데이터와 입력한 내용은 현재 탭에서만 사용합니다. **체험 가이드 → 체험 초기화**로 다시 시작할 수 있습니다. 실제 계정 동기화와 팀 알림은 동작하지 않습니다.

<details>
<summary>서버 없이 여는 단일 HTML 만들기</summary>

Node.js 24로 다음을 실행하고 생성된 `oneul.html`을 브라우저에서 열어 보세요. HTML을 만든 뒤에는 인터넷 연결이나 별도 서버가 필요 없습니다. 브라우저가 저장 공간을 차단하면 새로고침할 때 예시 데이터로 돌아갑니다.

```sh
cd frontend
npm ci
npm run export:demo -- dist/oneul.html
```

일반 `npm run build`는 기존 앱과 `dist/demo.html`을 함께 빌드하며, `dist`의 이전 파일을 교체합니다. 오프라인 사본은 보관할 위치로 옮겨 주세요.

</details>

## 오늘을 계획하고 내일로 이어가기

Google로 로그인해 **오늘**을 열어 보세요. 혼자서도 바로 시작할 수 있어요.

- **아침에는 계획을 세워요.** 수영처럼 시간이 정해진 일정은 **개인 약속 추가**로 등록하세요. 시간에 구애받지 않는 일은 **할 일 추가**로 적고 매일 반복하는 일은 **루틴**으로 묶어 두세요.
- **오후에는 25분만 집중해요.** 오늘 할 일 중 하나를 정하고 **집중 시작**을 누르세요. 25분이 짧거나 길다면 **시간 설정**에서 1분부터 180분까지 바꿀 수 있어요.
- **밤에는 내일 할 일을 골라요.** **회고**에서 독서 모임을 고르고 기억하고 싶은 한 줄을 남기세요. 아직 책을 예약하지 못했다면 **다음 책 예약하기**를 골라 내일로 옮기세요. 이번 주에 마친 할 일과 루틴은 **통계**에서 요일별로 볼 수 있어요.

휴대폰에서는 **오늘** 상단에서 루틴과 회고를 골라 보세요. [데스크톱](docs/readme/desktop.png)에서는 같은 메뉴를 누르면 해당 위치로 이동해요. 첫 이용 안내는 **프로필 설정 → 도움말**에서 다시 열 수 있어요.

## 모임에서 맡은 일도 내 하루에

독서 모임에서 3장 발표를 맡았다면 제목과 기한을 다시 적을 필요가 없어요. 모임 한 번을 **회차**라고 부릅니다. **회차 상세 → 준비**에서 **3장 발표 준비 → 내 오늘에 담기**를 누르면 내 준비 목록에 들어갑니다.

**개인 메모와 완료 여부는 나만 봅니다.** 42쪽에서 고른 첫 질문도 발표 전까지 나만의 메모로 남겨 둘 수 있어요. **회차에 공유**를 누르면 팀에 보일 제목과 선택한 기한을 먼저 확인할 수 있어요.

<details>
<summary>발표 준비를 담고 공유 범위를 확인하는 화면 보기</summary>

팀을 처음 만든다면 **팀 → 팀 만들기 → 첫 회차 만들기 → 준비 추가** 순서로 시작하세요. 이미 모임이 있다면 초대 링크로 참여할 수 있어요.

<picture>
  <source media="(max-width: 767px) and (prefers-reduced-motion: no-preference)" srcset="docs/readme/study-mobile.gif">
  <img src="docs/readme/study.png" alt="3장 발표 준비를 내 오늘에 담고 개인 메모를 쓴 뒤 팀에 보일 제목과 기한을 확인하는 과정">
</picture>

[예시 화면 크게 보기](docs/readme/study.png)

- **오늘 → 내 준비 → 출처 회차 열기**로 발표 자료와 모임 시간을 다시 확인하세요.
- 공유할 팀과 회차를 고르고 **기한도 공유**를 선택하면 기한까지 전달됩니다. **공개 내용 미리 보기**에서 확인한 뒤 **공유 확정**을 누르세요.
- 공유한 본인은 회차의 **공유된 할 일**에서 공개본을 철회할 수 있어요.

</details>

## 모바일 시연

[Galaxy S25로 보는 오늘과 팀 업무 · 48초](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-15-assets/galaxy-tour.mp4)

2026년 12월 15일 Galaxy S25에서 예시 데이터로 촬영한 화면에 설명을 붙였어요. 남은 할 일을 찾고 루틴을 기록한 뒤, AI 초안으로 수정할 항목과 팀에서 맡은 업무를 고르는 과정을 볼 수 있어요.

달력에서 날짜를 고르면 그날의 일정이 열립니다. 통계는 선택한 주의 계획과 실제로 마친 일을 따로 보여 줍니다.

![오늘 메뉴와 월간 달력, 할 일과 루틴의 주간 완료 기록](docs/readme/planner-views.png)

[오늘](docs/readme/today.png) · [달력](docs/readme/calendar.png) · [주간 통계](docs/readme/week.png) · [할 일 추가](docs/readme/task.png) · [루틴](docs/readme/routine.png) · [AI 초안](docs/readme/ai.png)

**친구 추가**에서 QR을 보여 주거나 일회용 링크를 보내세요. 친구가 요청을 보내고 내가 수락하면 대화할 수 있어요. 친구 메모는 나만 보고, 팀장이 등록하는 직책은 팀원 모두가 봅니다.

**팀 → 업무·응원**에서 **내 담당만**을 체크하고 **진행 중**을 누르면 [내가 진행 중인 업무](docs/readme/team.png)만 남아요. **수정**에서 상태를 바꾸거나 기한을 오늘 또는 내일로 정하세요.

<details>
<summary>팀 업무와 채팅에서 자료를 나누고 공지하는 방법</summary>

**팀 → 업무·응원**에서 업무를 배정하고 이번 주 달성 현황을 확인할 수 있습니다.

| 대화 | 여는 곳 | 내용을 볼 수 있는 사람 |
| --- | --- | --- |
| 친구 채팅 | 친구 요청을 수락한 뒤 친구 이름 선택 | 대화하는 두 사람 |
| 팀 채팅 | 팀 홈 → 팀 채팅 | 팀원 전체. 모임이 바뀌어도 이어집니다. |
| 통화 채팅 | 회차 상세 → 통화 채팅 | 통화에 참여하지 않은 팀원도 해당 회차에서 볼 수 있습니다. |

입력창 오른쪽의 **+** 버튼을 눌러 사진과 동영상 또는 오디오와 문서를 고르고 전송하세요. 파일은 보낸 대화에서만 열 수 있고 메시지당 **1개씩 최대 10 MiB**입니다. 글의 서식은 **마크다운 미리보기**에서 확인하세요. 기존 회차 자료는 **통화 채팅 → + → 회차 파일 주고받기**에 있습니다.

팀장은 통화 채팅에서 결정 사항을 공지로 보낼 수 있습니다. 휴대폰에서는 말풍선을 길게 누르고 PC에서는 우클릭하세요. **공지로 등록**을 선택한 뒤 내용과 수신자를 확인하고 발송하세요.

</details>

## 기술과 구조

### 화면에서 서버까지

[오늘 화면](https://oneul-shareroom.onrender.com/today)을 열면 브라우저가 HTML과 화면 파일을 받습니다. React는 로그인 상태를 확인한 뒤 오늘의 일정과 할 일을 요청합니다.

[![웹 요청과 응답 · 오늘 화면의 DNS 조회와 HTTPS 연결, HTML 응답, 세션 확인, 일정 조회와 JSON 응답 순서](docs/architecture/network-roundtrip.svg)](docs/architecture/network-roundtrip.svg)

[상세 아키텍처 Wiki](https://github.com/ljh8450/oneul-shareroom/wiki/서비스-아키텍처) | [Docker 빌드](Dockerfile) | [서버 의존성](backend/build.gradle) | [Flyway](backend/src/main/resources/db/migration) | [유입과 활동 지표](docs/search-performance.md) | [로컬 실행](#로컬-실행)

[![프론트엔드 현재 운영 · Cloudflare 공개 가이드와 동의 기반 GA4, Render에서 제공하는 웹·Android 앱과 Google 로그인 및 WebRTC 경로](docs/architecture/frontend-current.svg)](docs/architecture/frontend-current.svg)

[![백엔드 현재 운영 · 한 컨테이너 안의 Spring Boot와 PostgreSQL, 외부 API, 마스터 전용 유입과 활동 통계](docs/architecture/backend-current.svg)](docs/architecture/backend-current.svg)

<details>
<summary>고가용성과 대규모 트래픽을 위한 확장 설계안 보기 · 프론트엔드와 백엔드</summary>

[![프론트엔드 확장 설계안 · 점진 배포와 복구, 공개 가이드와 개인 화면의 캐시·보안 정책, 웹 성능과 오류 관측](docs/architecture/frontend-future.svg)](docs/architecture/frontend-future.svg)

[![백엔드 확장 설계안 · 가용 영역별 Kubernetes 배포와 RDS, JPA·JPQL 조회 최적화, SQS 작업과 Kafka 이벤트 처리](docs/architecture/backend-future.svg)](docs/architecture/backend-future.svg)

</details>

### 하루를 따라가는 데이터

- **오늘 조회**　`GET /api/today`를 받으면 서버가 서울 시간 기준으로 하루의 시작과 끝을 정합니다. 개인 일정은 소유자 기준으로 조회하고 모임은 현재 참여 중인 팀에서 가져옵니다. 화면에서 두 목록을 시작 시각순으로 정렬합니다. [하루 조회](backend/src/main/java/com/oneul/shareroom/today/application/TodayService.java) | [조회 조건](backend/src/main/java/com/oneul/shareroom/today/infrastructure/PlannerRepository.java) | [화면 구성](frontend/src/features/today/TodayPage.tsx)
- **저장 재시도**　발표 준비를 저장한 직후 응답이 끊겨도 같은 계정에서 같은 요청 키와 내용으로 다시 보내면 할 일은 한 건만 남습니다. 요청 키와 할 일을 한 트랜잭션에 저장합니다. [중복 검사](backend/src/main/java/com/oneul/shareroom/api/WriteRequests.java) | [재시도 흐름도](https://github.com/ljh8450/oneul-shareroom/wiki/서비스-아키텍처#할-일-저장과-재시도)
- **AI 초안**　서버는 초안을 요청받으면 작업 번호를 먼저 돌려줍니다. 같은 앱의 워커가 권한과 일일 호출 한도를 확인한 뒤 OpenAI API를 호출합니다. 사용자가 검토하고 적용한 항목만 일정에 반영합니다. [작업 처리](backend/src/main/java/com/oneul/shareroom/ai/application/AiWorker.java) | [검토와 적용](backend/src/main/java/com/oneul/shareroom/ai/web/AiController.java)
- **집중과 알림**　집중 타이머는 브라우저에 계정별 종료 시각을 저장해 새로고침 후 남은 시간을 계산합니다. 개인 약속 알림은 서버의 예약 작업이 발송 시각과 수신 권한을 확인한 뒤 Web Push로 보냅니다. [집중 타이머](frontend/src/features/today/FocusTimer.tsx) | [알림 발송](backend/src/main/java/com/oneul/shareroom/push/application/PersonalPushWorker.java)
- **회고와 이월**　회고 메모 저장과 선택한 할 일의 날짜 변경을 하나의 트랜잭션에서 처리합니다. 다른 기기에서 먼저 완료한 일이 있으면 변경을 취소하고 최신 목록에서 다시 선택하도록 안내합니다. [서버의 이월 처리](backend/src/main/java/com/oneul/shareroom/today/application/Reflections.java) | [다시 선택하는 화면](frontend/src/features/today/ReflectionPanel.tsx)
- **통화와 발표**　Spring이 회차 접근과 연결 정보 교환을 맡습니다. 회차 변경은 SSE로 알리고 음성과 화면은 참가자 사이의 WebRTC로 전송합니다. 직접 연결이 어려운 환경에서는 설정한 TURN 서버를 경유할 수 있습니다. [회차 이벤트](backend/src/main/java/com/oneul/shareroom/meeting/live/web/LiveMeetingController.java) | [통화 연결](frontend/src/features/meeting/live/meetingCall.ts)

### 개인 메모가 팀에 보이지 않는 이유

팀의 발표 준비를 내 목록에 담는 동작과 내 할 일을 회차에 공유하는 동작은 별개입니다. 아래는 지민이 **기한도 공유**를 선택한 경우입니다.

<picture>
  <source media="(max-width: 767px)" srcset="docs/readme/sharing-mobile.svg">
  <img src="docs/readme/sharing.svg" alt="개인 원본에 있는 발표 제목과 선택한 기한을 별도 공개본에 저장합니다. 팀에는 개인 메모와 완료 여부가 전달되지 않습니다.">
</picture>

[공유 구조 크게 보기](docs/readme/sharing.svg) | [공유 요청](frontend/src/features/today/TaskShareDialog.tsx) | [공유 처리](backend/src/main/java/com/oneul/shareroom/today/application/TaskShares.java) | [공개본 테이블](backend/src/main/resources/db/migration/V12__add_personal_task_shares.sql)

1. **담기**　같은 사람이 같은 준비를 두 번 담아도 개인 할 일은 하나만 생깁니다. PostgreSQL에서 소유자와 준비 항목의 조합을 [고유 키](backend/src/main/resources/db/migration/V6__create_personal_tasks.sql)로 관리합니다.
2. **확인**　공유를 확정하면 서버가 팀 멤버 자격과 대상 회차를 확인하고 요청자가 원본 소유자인지 검사합니다. 미리 본 제목이나 공개할 기한이 바뀌었다면 `409`를 반환하고 다시 확인하도록 안내합니다.
3. **공유**　공개본에는 그 시점의 제목과 선택한 기한을 복사합니다. 이후 원본을 수정해도 공개본은 유지됩니다. 같은 회차에 같은 원본을 다시 공유해도 유효한 공개본은 하나만 남습니다.

### 자동 검증과 실기기 개선

[GitHub Actions](.github/workflows/pr-checks.yml)는 PR마다 Spring 테스트와 실행 JAR 빌드 및 프론트엔드 타입 검사와 빌드를 진행합니다. PostgreSQL 통합 테스트에는 Testcontainers를 사용합니다. OpenAPI 문법과 내부 참조도 별도로 검사합니다.

**[모바일 스크롤 거리 54.6% 감소](https://github.com/ljh8450/oneul-shareroom/pull/122)**

다음 모임을 저장할 때 긴 자료 목록을 접고 선택한 건수를 표시했습니다. Galaxy S25에서 자료 8건 중 아무것도 선택하지 않고 저장하는 과정을 전후 3회씩 자동 측정했습니다. 스크롤 거리 중앙값은 1201.7px에서 545.3px로 줄었습니다.

**[Android 앱 전환 중 화면 공유 유지](https://github.com/ljh8450/oneul-shareroom/pull/105)**

다른 앱을 열면 브라우저가 발표 권한 갱신을 멈춰 약 71초 뒤 공유가 끊겼습니다. Android 전경 서비스가 직접 권한을 갱신하도록 바꿨습니다. Galaxy S25와 PC로 회차에 재입장해 공유를 다시 시작한 지 191초 후에도 PC에서 영상이 갱신됐습니다.

**[웹과 설치형 앱에서 로그인 유지](https://github.com/ljh8450/oneul-shareroom/pull/161)**

Google 로그인에 성공하면 세션과 쿠키를 최대 30일 유지합니다. Galaxy S25에서 새로 로그인하고 31분 뒤 설치형 웹 앱과 Chrome을 다시 열어 로그인 없이 오늘 화면으로 돌아오는 것을 확인했습니다.

## 로컬 실행

<details>
<summary>Windows에서 PowerShell로 실행하기</summary>

JDK 25와 Node.js 24 및 Docker Desktop의 Linux 엔진이 필요합니다. 두 터미널 모두 저장소 루트에서 시작합니다.

휴대용 환경에서는 저장소 옆 `.dev-tools` 폴더에 `jdk-25.0.5.1+2`와 `node-v24.22.3-win-x64`를 두고 각 터미널에서 `& .\scripts\Enter-Development.ps1`을 실행합니다. 다른 위치는 `-ToolsPath`로 지정합니다.

**1. 처음 한 번만 환경 파일 준비하기**

`.env.example`을 `.env`로 복사합니다. `SPRING_DATASOURCE_PASSWORD`와 `SPRING_FLYWAY_PASSWORD`에 같은 로컬 전용 비밀번호를 넣습니다.

Google 로그인까지 사용하려면 테스트용 웹 클라이언트에 리디렉션 URI `http://localhost:5173/login/oauth2/code/google`을 등록합니다. `.env`에서 `GOOGLE_CLIENT_ID`와 `GOOGLE_CLIENT_SECRET`의 주석을 풀고 값을 입력합니다. 인증 테스트는 모의 OIDC 공급자를 사용합니다.

**2. 첫 번째 터미널에서 PostgreSQL과 백엔드 시작하기**

`docker compose up -d --wait postgres`로 로컬 DB를 시작합니다. 준비가 끝나면 아래 명령으로 환경 변수를 불러오고 Spring Boot를 실행합니다.

```powershell
$allowed = @(
    'SPRING_DATASOURCE_*'
    'SPRING_FLYWAY_*'
    'GOOGLE_CLIENT_ID'
    'GOOGLE_CLIENT_SECRET'
    'SHAREROOM_PUBLIC_ORIGIN'
    'SHAREROOM_PUSH_*'
    'SHAREROOM_VAPID_*'
    'SHAREROOM_MEDIA_*'
)
$lines = Get-Content .env
$pattern = '^([A-Z_]+)=(.*)$'
foreach ($line in $lines) {
  if ($line -cmatch $pattern) {
    $key = $Matches[1]
    $val = $Matches[2]
    foreach ($name in $allowed) {
      if ($key -like $name) {
        Set-Item "Env:$key" $val
      }
    }
  }
}
Set-Location backend
.\gradlew.bat bootRun
```

**3. 두 번째 터미널에서 프론트엔드 시작하기**

```powershell
Set-Location frontend
npm.cmd ci
npm.cmd run dev
```

[백엔드 상태](http://localhost:8080/actuator/health)에서 `UP`을 확인하고 [로컬 서비스](http://localhost:5173/)를 엽니다.

</details>

[프로젝트 Wiki](https://github.com/ljh8450/oneul-shareroom/wiki) | [Android 빌드](android/README.md) | [통화 설정](docs/pilot/issue-54-meeting-media.md)
