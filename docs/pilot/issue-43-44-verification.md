# #43·#44 반복 루틴, 회고, 집중과 선택 공유 검증

2026-12-05 KST · `feature/personal-planning` · [이슈 #43](https://github.com/ljh8450/oneul-shareroom/issues/43) · [이슈 #44](https://github.com/ljh8450/oneul-shareroom/issues/44)

## AT-17 · 반복 루틴

- [x] 예시 또는 직접 입력한 루틴을 기본값으로 고른다. 매일·평일 조건을 적용하고 같은 날짜의 두 요청이 같은 항목 ID를 반환한다.
- [x] 오늘만 다른 템플릿으로 바꾸고 돌아오면 완료·순서·분량·메모가 복원된다. 오늘 건너뛰어도 다음 날에는 기본 분량과 미완료 상태로 준비되고 이전 메모는 날짜를 붙여 보여 준다.

모의 OIDC의 같은 계정 두 세션과 PostgreSQL에서 기본값, 금요일·토요일 조건, 오래된 버전의 저장 거절을 확인했다. Chrome 데스크톱에서 진행을 저장한 뒤 모바일 크기의 브라우저에서도 같은 완료와 메모를 열었다. [루틴과 회고 화면](screenshots/issue-41-44/43-routine-reflection-desktop.png)

## AT-18 · 회고와 이월

- [x] 회고와 선택한 미완료 이동을 함께 저장한다. 버전이 맞지 않는 항목을 섞어 보내면 회고와 앞선 작업 이동도 롤백된다. 같은 키 재시도와 이미 이동한 항목 재요청에서 중복 이동이 발생하지 않았다.
- [x] 다음 날짜에 원래 할 일 ID, 기한과 메모를 확인했다. 이동한 항목은 같은 회고의 후보에서 빠지고 앞서 완료한 작업은 서울 완료 날짜의 주간 집계에 남았다.

## AT-19 · 집중 타이머

- [x] 모바일 크기 Chrome에서 25분 타이머를 시작하고 새로고침했다. 저장된 종료 시각으로 남은 시간이 복원됐고 중지하면 25:00으로 돌아갔다. 다른 독립 브라우저에는 같은 사용자의 타이머가 시작되지 않았다. [새로고침 뒤 타이머](screenshots/issue-41-44/43-focus-mobile.png)

## AT-19 · 선택 공유와 철회

- [x] 팀과 회차를 고른 뒤 제목과 선택한 기한의 공개본을 미리 봤다. 확인 뒤 원본이 바뀌면 `409`로 다시 확인을 요청했다. 첫 저장 응답을 유실시킨 뒤 같은 키로 재시도해 공개본 한 건을 받았다.
- [x] 다른 활성 멤버의 모바일 화면과 공유 응답에는 공개 제목·기한과 공유 식별 정보만 표시됐다. 원본 편집 후 공개본은 유지됐고 외부인과 제외된 멤버의 목록·직접 조회는 `404`였다.
- [x] 공유를 철회하면 회차 목록과 직접 조회에서 빠졌다. 개인 할 일의 제목·완료·메모는 남았다. 모바일에서 공유한 멤버를 제외하면 그 공유본도 비공개 상태가 됐다.

[공유 전 확인](screenshots/issue-41-44/44-share-preview-desktop.png) · [다른 멤버에게 보이는 공개본](screenshots/issue-41-44/44-shared-task-mobile.png)

## 재현

1. Java 25, Node.js 24, Docker PostgreSQL 17.12, Chrome과 Playwright를 준비한다. `frontend`에서 `npm run build`, `scripts/openapi`에서 `npm run check`를 실행한다.
2. `SHAREROOM_TEAM_BROWSER_SMOKE`에 `scripts/team-browser-smoke.mjs`의 절대 경로를 넣고 `SHAREROOM_ROUTINE_BROWSER_SMOKE`와 `SHAREROOM_SHARE_TASK_BROWSER_SMOKE`를 `1`로 설정한다. Playwright가 외부에 설치돼 있으면 `SHAREROOM_PLAYWRIGHT_MODULE`에 `playwright-core/index.mjs`의 절대 경로를 넣는다.
3. `backend`에서 `./gradlew.bat test bootJar --rerun-tasks`를 실행한다. Chrome 캡처는 데스크톱 1440×900과 모바일 390×844 크기의 별도 모의 로그인 세션에서 기록했다.

전체 백엔드 90건과 JAR, React 타입 검사·빌드, 두 OpenAPI 사본 검사에 통과했다. 첫 루틴 브라우저 검증에서 선택란의 이름이 옵션 텍스트와 합쳐지는 문제를 고치고 실제 동선을 다시 실행했다.

실제 Google 계정과 모바일 실기기에서 진행하는 HTTPS 인수는 미실행이다.
