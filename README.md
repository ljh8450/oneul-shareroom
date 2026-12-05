# 오늘, 공유함
오늘 할 일도, 오늘 해낸 일도. 친구와 나누고 서로 응원하는 루틴 플래너입니다.
## 어떻게 쓰나요?
1. 앱을 열면 평소 루틴이 오늘 목록에 준비됩니다. 시험이나 발표가 있는 날에는 다른 템플릿으로 바꿀 수 있어요.
2. 할 일을 체크하고, 이어서 볼 내용은 개인 메모에 남겨요.
3. 친구에게 보여 주고 싶은 계획과 성과만 골라 마을 광장에 올려요.
4. 서로 응원하고, 이번 주에 완료한 일과 함께 나눈 성과를 돌아봐요.
## 프로토타입 기능 시연

브라우저 체험판에서 예시 데이터로 시연했습니다.

<details open>
<summary>오늘 루틴 체크</summary>

평소 루틴에서 할 일을 체크하면 완료 개수가 바뀝니다.

![오늘 루틴 체크 시연](https://github.com/user-attachments/assets/52554a43-a3a3-4342-9fa6-876f14ad063b)

</details>

<details>
<summary>오늘 계획 바꾸기</summary>

시험 준비 템플릿을 오늘 계획에 적용합니다.

![오늘 계획 바꾸기 시연](https://github.com/user-attachments/assets/420c60d9-b924-41df-999c-6839d0177e4c)

</details>

<details>
<summary>개인 메모</summary>

할 일을 다시 열었을 때 이어서 볼 메모를 남깁니다.

![개인 메모 시연](https://github.com/user-attachments/assets/b5e38f5d-0316-43ca-b9af-39657d867c1a)

</details>

<details>
<summary>오늘 계획 공유</summary>

보여 줄 항목만 선택해 친구 마을 광장에 올립니다.

![오늘 계획 공유 시연](https://github.com/user-attachments/assets/cc9f88a7-d590-4607-8c6e-6b8547cef892)

</details>

<details>
<summary>오늘 한 일 공유</summary>

완료한 일과 짧은 한 줄을 골라 광장에 올립니다.

![오늘 한 일 공유 시연](https://github.com/user-attachments/assets/2de9cdc6-827e-4a76-9d20-d529b3398a05)

</details>

<details>
<summary>친구 응원</summary>

친구의 글에서 응원을 누르면 상태와 개수가 바뀝니다.

![친구 응원 시연](https://github.com/user-attachments/assets/51d42db1-ab33-4668-a66f-788ff3618ca6)

</details>

<details>
<summary>주간 기록</summary>

이번 주에 완료한 일과 친구들과 나눈 성과를 확인합니다.

![주간 기록 시연](https://github.com/user-attachments/assets/5a8d497c-28fd-4de8-8b4c-dc25b5bbd763)

</details>

## 개발 현황
비공개 2인 스터디 파일럿을 Render와 Supabase의 싱가포르 리전에 배포했습니다. 배포 기준 커밋 `4f7147b`에서 HTTPS와 실제 Google 로그인, Windows 팀장의 팀 생성과 Android 멤버의 초대 수락, 팀 외부 계정의 접근 차단을 확인했습니다. [배포 및 인수 결과](https://github.com/ljh8450/oneul-shareroom/issues/28)

다음으로 실제 스터디 두 회차에서 지난 원문과 바뀐 모임 시각을 다시 찾고, 오늘 목록에 담은 준비를 이어서 할 수 있는지 확인합니다. [두 회차 파일럿](https://github.com/ljh8450/oneul-shareroom/issues/29)

Windows 로컬 개발에는 Eclipse Temurin `25.0.5.1+2`, Node.js `24.22.3`, Docker Desktop의 Linux 엔진을 사용합니다. 휴대용 ZIP을 사용하는 경우 저장소와 같은 높이의 `.dev-tools` 폴더에 `jdk-25.0.5.1+2`와 `node-v24.22.3-win-x64` 디렉터리를 풀고, 저장소 루트에서 `& .\scripts\Enter-Development.ps1`을 실행합니다. 런타임을 다른 위치에 뒀다면 `-ToolsPath`로 경로를 지정할 수 있습니다. Docker Desktop을 시작한 뒤 `git status`, `java -version`, `node --version`, `docker info`, `docker compose version`으로 확인합니다.

로컬 DB를 처음 준비할 때는 저장소 루트의 `.env.example`을 `.env`로 복사하고 두 비밀번호 값을 같은 로컬 전용 값으로 바꿉니다. `docker compose up -d --wait postgres`를 실행하면 `127.0.0.1:5432`에서 `oneul-shareroom`을 사용할 수 있습니다. 아래 명령은 `.env`의 데이터베이스, 로그인, 선택형 Web Push 설정을 현재 PowerShell에 적용하고, Flyway 마이그레이션과 Hibernate 스키마 검증을 거쳐 백엔드를 시작합니다.

```powershell
Get-Content -LiteralPath .env | ForEach-Object {
    if ($_ -match '^(SPRING_(?:DATASOURCE|FLYWAY)_[A-Z_]+|GOOGLE_CLIENT_(?:ID|SECRET)|SHAREROOM_(?:PUBLIC_ORIGIN|PUSH_(?:WORKER_ENABLED|SUBJECT)|VAPID_(?:PUBLIC|PRIVATE)_KEY|MEDIA_(?:STUN_URLS|TURN_URLS|TURN_SECRET|RELAY_ONLY)))=(.*)$') {
        Set-Item -LiteralPath "Env:$($Matches[1])" -Value $Matches[2]
    }
}
Set-Location backend
.\gradlew.bat bootRun
```

실제 Google 로그인을 확인하려면 Google Cloud의 테스트용 웹 클라이언트에 리디렉션 URI인 `http://localhost:5173/login/oauth2/code/google`을 등록하고, 로컬 `.env`에 `GOOGLE_CLIENT_ID`와 `GOOGLE_CLIENT_SECRET`을 설정합니다. 위 명령으로 백엔드를 시작한 뒤 Vite의 `http://localhost:5173/oauth2/authorization/google`을 브라우저에서 엽니다. 인증 테스트는 로컬 모의 OIDC 공급자를 사용합니다.

## 프로젝트 문서
- [회차 통화의 TURN 설정과 두 기기 인수](docs/pilot/issue-54-meeting-media.md)
- [초기 개발 기획안](https://github.com/ljh8450/oneul-shareroom/wiki)
- [데일리 개발 기록 안내](https://github.com/ljh8450/oneul-shareroom/wiki#%EB%8D%B0%EC%9D%BC%EB%A6%AC-%EA%B0%9C%EB%B0%9C-%EA%B8%B0%EB%A1%9D)
- [데일리 개발 기록 양식](https://github.com/ljh8450/oneul-shareroom/wiki/Daily-Log-Template)
