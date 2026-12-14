# 오늘, 공유함

스터디에서 정한 다음 일정과 내가 맡은 준비를 **오늘** 화면에서 다시 찾는 플래너입니다.

독서 모임에서 다음 발표를 맡았다면 회차에 남은 자료를 열어 보세요. 내 할 일에 발표 준비를 담고 팀에는 함께 볼 내용만 공유할 수 있어요.

[서비스 열기](https://oneul-shareroom.onrender.com/) | [36초 시연 영상 MP4 다운로드](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/tour.mp4) | [최신 기획안](https://github.com/ljh8450/oneul-shareroom/wiki) | [12월 14일 변경점](https://github.com/ljh8450/oneul-shareroom/wiki/26%E2%80%9012%E2%80%9014)

## 어떻게 쓰나요?

1. **오늘**에서 다음 모임과 할 일을 확인하고 발표 준비 시간을 정해요.
2. **팀**에서 담당자와 기한을 확인하고 맡은 일을 마치면 완료로 바꿔요.
3. **회차 채팅**에서 준비 상황을 공유하고 회차 첨부에 발표 자료를 올려요.
4. **이번 주**에서 함께 끝낸 업무를 돌아보고 동료에게 응원을 보내요.

## 기능 시연

Galaxy S25에서 예시 데이터로 촬영한 **12월 14일 개발판**입니다. 개인 집중 시간 설정과 팀 업무 및 응원 등은 운영 반영 전입니다.

<details open>
<summary>36초로 보는 독서 모임의 하루</summary>

![오늘 일정부터 발표 준비와 회차 채팅을 거쳐 팀 응원과 고객센터까지 이어지는 시연](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/tour.gif)

</details>

<details>
<summary>집중 시간 설정</summary>

오늘 화면에서 시간 설정을 누르세요. 1분부터 180분까지 정할 수 있어요.

![45분을 선택하고 집중 타이머를 시작하는 과정](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/focus.gif)

</details>

<details>
<summary>팀 업무와 담당자</summary>

팀 화면의 두 번째 탭에서 내 담당만 골라 보세요. 수정 화면에서 기한과 상태를 바꾸고 메모를 남길 수 있어요.

![발표 준비 업무 목록과 담당자 및 기한 편집](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/team.gif)

</details>

<details>
<summary>채팅과 파일 공유</summary>

회차에서 더보기를 열고 채팅을 선택하세요. 마크다운으로 적은 체크리스트를 공유하고 회차 파일 주고받기에서 자료를 찾을 수 있어요.

![체크리스트가 있는 대화에서 발표 자료로 이동](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/chat.gif)

</details>

<details>
<summary>주간 요약과 응원</summary>

이번 주에 마친 업무를 확인하고 팀원에게 응원을 보내세요. 팀 간 응원은 두 팀장이 연결에 동의한 뒤에 열려요.

![주간 달성 내역과 팀원 응원 문구 선택](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/week.gif)

</details>

<details>
<summary>고객센터와 내 문의</summary>

프로필 설정의 고객센터나 알림함 상단의 문의하기를 누르세요. 팀이 없어도 일반 문의를 보내고 내 문의에서 답변을 확인할 수 있어요.

![고객센터로 가는 두 경로와 문의 접수 화면](https://raw.githubusercontent.com/wiki/ljh8450/oneul-shareroom/26-12-14-assets/help.gif)

</details>

## 개발 현황

- **운영판**에서는 Google 로그인 후 팀 초대와 회차 운영을 이용할 수 있습니다. 두 계정으로 채팅과 답장을 확인했고 PNG와 TXT는 내려받은 파일이 원본과 일치했습니다.
- **개발판**에서는 집중 시간 설정과 팀 업무 관리 및 응원을 추가했습니다. 채팅 서식과 파일 이동을 개선했고 팀 없이도 고객센터를 이용할 수 있습니다. [검증 범위와 남은 작업](https://github.com/ljh8450/oneul-shareroom/wiki/26%E2%80%9012%E2%80%9014)

<details>
<summary>Windows 로컬 실행 방법</summary>

Windows 로컬 개발에는 Eclipse Temurin `25.0.5.1+2`와 Node.js `24.22.3` 및 Docker Desktop의 Linux 엔진을 사용합니다. 휴대용 ZIP을 사용하는 경우 저장소와 같은 높이의 `.dev-tools` 폴더에 `jdk-25.0.5.1+2`와 `node-v24.22.3-win-x64` 디렉터리를 풀고 저장소 루트에서 `& .\scripts\Enter-Development.ps1`을 실행합니다. 런타임을 다른 위치에 뒀다면 `-ToolsPath`로 경로를 지정할 수 있습니다. Docker Desktop을 시작한 뒤 `git status`, `java -version`, `node --version`, `docker info`, `docker compose version`으로 확인합니다.

로컬 DB를 처음 준비할 때는 저장소 루트의 `.env.example`을 `.env`로 복사하고 두 비밀번호 값을 같은 로컬 전용 값으로 바꿉니다. `docker compose up -d --wait postgres`를 실행하면 `127.0.0.1:5432`에서 `oneul-shareroom`을 사용할 수 있습니다. 아래 명령은 `.env`의 데이터베이스, 로그인, 선택형 Web Push 설정을 현재 PowerShell에 적용하고 Flyway 마이그레이션과 Hibernate 스키마 검증을 거쳐 백엔드를 시작합니다.

```powershell
Get-Content -LiteralPath .env | ForEach-Object {
    if ($_ -match '^(SPRING_(?:DATASOURCE|FLYWAY)_[A-Z_]+|GOOGLE_CLIENT_(?:ID|SECRET)|SHAREROOM_(?:PUBLIC_ORIGIN|PUSH_(?:WORKER_ENABLED|SUBJECT)|VAPID_(?:PUBLIC|PRIVATE)_KEY|MEDIA_(?:STUN_URLS|TURN_URLS|TURN_SECRET|RELAY_ONLY)))=(.*)$') {
        Set-Item -LiteralPath "Env:$($Matches[1])" -Value $Matches[2]
    }
}
Set-Location backend
.\gradlew.bat bootRun
```

별도 터미널에서 저장소 루트를 열고 `npm.cmd --prefix frontend ci`와 `npm.cmd --prefix frontend run dev`를 차례로 실행합니다.

실제 Google 로그인을 확인하려면 Google Cloud의 테스트용 웹 클라이언트에 리디렉션 URI인 `http://localhost:5173/login/oauth2/code/google`을 등록하고 로컬 `.env`에 `GOOGLE_CLIENT_ID`와 `GOOGLE_CLIENT_SECRET`을 설정합니다. 위 명령으로 백엔드를 시작한 뒤 Vite의 `http://localhost:5173/oauth2/authorization/google`을 브라우저에서 엽니다. 인증 테스트는 로컬 모의 OIDC 공급자를 사용합니다.

</details>

## 프로젝트 문서

- [최신 기획안](https://github.com/ljh8450/oneul-shareroom/wiki)
- [초기 개발 기획안](https://github.com/ljh8450/oneul-shareroom/wiki/초기-개발-기획안)
- [12월 14일 개발 기록](https://github.com/ljh8450/oneul-shareroom/wiki/26%E2%80%9012%E2%80%9014)
- [날짜별 개발 기록](https://github.com/ljh8450/oneul-shareroom/wiki#데일리-개발-기록)
- [데일리 개발 기록 양식](https://github.com/ljh8450/oneul-shareroom/wiki/Daily-Log-Template)
- [회차 통화의 TURN 설정과 두 기기 인수](docs/pilot/issue-54-meeting-media.md)
