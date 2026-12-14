# 오늘, 공유함

**나의 계획부터 우리의 약속까지 오늘 하루를 함께하는 플래너**

디스코드에서 정한 모임 시간이 바뀌면 카카오톡 대화를 뒤져야 했습니다. 그래서 모임 한 번을 **회차**로 묶었습니다. 회차를 열면 최신 일정과 발표 자료를 확인하고 내 준비를 고를 수 있습니다.

[오픈 베타 시작하기](https://oneul-shareroom.onrender.com/) | [모바일 시연](#모바일-시연) | [기술과 구조](#기술과-구조)

Google로 로그인한 뒤 **오늘**에서 개인 일정을 관리하거나 **팀 → 팀 만들기**로 모임을 시작하세요. 초대 링크로도 참여할 수 있습니다. 처음 보이는 이용 안내는 **프로필 설정 → 도움말**에서 다시 열 수 있습니다.

## 독서 모임 발표 준비하기

팀 홈에서 **회차 상세**를 열고 내가 맡은 **3장 발표 준비** 아래에서 **내 오늘에 담기**를 누르세요.

<picture>
  <source media="(max-width: 767px) and (prefers-reduced-motion: no-preference)" srcset="docs/readme/study-mobile.gif">
  <img src="docs/readme/study.png" alt="3장 발표 준비를 내 오늘에 담고 개인 메모를 쓴 뒤 팀에 보일 제목과 기한을 확인하는 과정">
</picture>

예시 데이터로 재현한 준비 과정입니다. [크게 보기](docs/readme/study.png)

- **오늘 → 내 준비**에서 메모를 쓰고 완료를 표시하세요. **출처 회차 열기**를 누르면 발표 자료를 다시 찾을 수 있습니다.
- **회차에 공유**에서 팀과 회차를 고르세요. 제목과 선택한 기한을 미리 본 뒤 **공유 확정**을 누릅니다. **개인 메모와 완료 여부는 나만 봅니다.**

새 팀에서는 팀장이 **첫 회차 만들기 → 준비 추가**로 할 일을 먼저 등록합니다.

## 모바일 시연

| 하고 싶은 일 | 시작하는 곳 |
| --- | --- |
| 집중할 시간 정하기 | 오늘 → 시간 설정 |
| 업무 배정과 이번 주 달성 확인 | 팀 홈 → `업무·응원` |
| 친구와 둘이 대화하기 | 친구 → 친구 추가 → 상대가 수락한 뒤 친구 이름 선택 |
| 팀원과 평소에 대화하기 | 팀 홈 → 팀 채팅 |
| 이번 모임에서 발표 자료 나누기 | 회차 상세 → 통화 채팅 → `+` → 파일 |
| 채팅에 사진이나 영상 보내기 | 입력창 오른쪽 `+` → 사진 또는 동영상 → 전송 |
| 보낼 글의 서식 확인하기 | 입력창 오른쪽 `+` → 마크다운 미리보기 |

**누구에게 보이나요?** 친구 채팅은 두 사람만 보고 팀 채팅은 모임이 바뀌어도 이어집니다. 통화 채팅은 해당 회차에 남습니다. 통화에 참여하지 않은 팀원도 볼 수 있습니다.

세 채팅 모두 사진과 동영상 외에 오디오와 문서도 보낼 수 있습니다. 메시지당 **파일 1개씩 최대 10 MiB**까지 첨부할 수 있습니다. 파일은 보낸 대화에서만 열립니다. 기존 회차 자료는 **통화 채팅 → `+` → 회차 파일 주고받기**에서 찾으세요.

팀장은 통화 채팅에서 결정 사항을 공지로 보낼 수 있습니다. 휴대폰에서는 말풍선을 길게 누르고 PC에서는 우클릭하세요. **공지로 등록**을 선택한 뒤 내용과 수신자를 확인하고 발송하세요.

<details>
<summary>독서 모임의 하루 보기 (36초)</summary>

2026년 12월 14일 Galaxy S25에서 예시 데이터로 촬영했습니다. [MP4 다운로드](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/tour.mp4)

![집중 타이머를 시작하고 팀 업무를 마친 뒤 자료를 공유하고 동료에게 응원을 보내는 화면](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/tour.gif)

</details>

## 기술과 구조

React 화면과 Spring Boot API를 하나의 Docker 이미지로 빌드해 Render에서 실행합니다. 서버는 개인 할 일의 소유자와 팀 멤버 자격을 확인한 뒤 공유할 내용을 별도로 저장합니다. 원본을 수정해도 이미 공유한 내용은 그대로 유지됩니다.

```mermaid
flowchart LR
    A[웹과 모바일] --> B[Spring Boot]
    B <--> D[Google 로그인]
    B <--> C[(PostgreSQL)]
    B --> E[푸시 알림]
```

- **화면**　React 19 / TypeScript / Vite / PWA / Android TWA
- **서버**　Java 25 / Spring Boot 4 / Google OIDC / Spring Session JDBC
- **데이터**　PostgreSQL (Supabase) / JPA / Flyway
- **통화와 알림**　WebRTC / Web Push
- **검증**　GitHub Actions / Testcontainers

### 실제 기기에서 개선한 세 가지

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
