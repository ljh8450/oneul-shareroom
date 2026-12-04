# #40 3~5인 반복 스터디 검증

2026-12-05 KST · [이슈 #40](https://github.com/ljh8450/oneul-shareroom/issues/40)

## 로컬 재현

Windows에서 Java 25, Node.js 24, Chrome, Playwright와 Docker를 사용했다. Chrome 프로필은 계정별로 분리했고, 데스크톱 1440×900과 모바일 390×844 화면을 사용했다. 로그인은 모의 OIDC, 저장소는 Testcontainers PostgreSQL 17.12, 원문은 브라우저 테스트가 제공하는 합성 문서다. 테스트 시나리오는 [repeat-pilot-browser-smoke.mjs](../../scripts/repeat-pilot-browser-smoke.mjs)에 있다.

| 인수 범위 | 3인 | 4인 | 5인 | 확인한 동작 |
| --- | --- | --- | --- | --- |
| AT-05·09 | 통과 | 통과 | 통과 | 첫 회차 마무리에서 자료와 준비를 둘째 회차로 이어 왔다. 변경 전후 같은 둘째 회차 주소에서 시각을 조회했고 각 참가자가 첫 회차 출처를 따라 합성 원문 본문을 새 탭에서 열었다. |
| AT-10·11의 기한 및 개인 준비 | 통과 | 통과 | 통과 | 팀장을 포함해 각자 공통 준비를 두 번 담아도 계정별 한 건이 유지됐다. 지정 준비는 담당자만 담을 수 있었고 시각 변경 뒤 기존 개인 메모·완료 상태와 고정 기한을 다시 확인했다. |
| AT-03·10·11의 접근 권한 | 통과 | 통과 | 통과 | 외부인과 제외된 멤버의 팀·회차·자료 조회가 거절됐다. A와 외부인의 B 개인 항목 조회·수정도 거절됐다. 제외된 B에게는 자기 메모와 완료 상태가 남고 팀 출처와 기한이 빠졌다. |

첫 실행은 완료 체크가 서버 응답 뒤 반영되기 전에 브라우저 테스트가 값을 검사해 멈췄다. 클릭 뒤 완료 안내를 기다리도록 테스트를 고쳤고, 재실행에서 세 규모를 모두 통과했다. 이후 같은 브라우저 시나리오가 포함된 전체 백엔드 테스트 80건과 프런트엔드 빌드도 통과했다.

Chrome 실행 화면에서 [기존 회차 준비 추가](screenshots/issue-40/38-add-preparation-desktop.png), [시각 변경 뒤 둘째 회차](screenshots/issue-40/40-second-round.png), [첫 회차 자료 출처](screenshots/issue-40/40-first-round-source.png), [오늘에 저장된 공통 준비](screenshots/issue-40/40-personal-preparation.png), [외부 계정의 회차 접근 차단](screenshots/issue-40/40-outsider-denied.png)을 캡처했다. 화면의 계정과 준비 내용은 테스트 데이터다.

프런트엔드를 `npm run build`로 빌드한다. `SHAREROOM_TEAM_BROWSER_SMOKE`에 `scripts/team-browser-smoke.mjs`의 절대 경로를, `SHAREROOM_REPEAT_PILOT_SMOKE`에 `1`을 설정한다. Playwright가 프로젝트 밖에 설치됐다면 `SHAREROOM_PLAYWRIGHT_MODULE`에 설치된 `playwright-core/index.mjs`의 절대 경로를 설정한다. 백엔드 폴더에서 아래 명령을 실행한다.

```powershell
.\gradlew.bat test --rerun-tasks --tests '*OidcSessionIntegrationTest.runsTeamAcceptanceInChromeWithMockOidcAndPostgres'
```

## 실제 운영 확인 · 미실행

팀장 1명을 포함한 3~5명이 비공개 HTTPS에서 각자의 계정으로 같은 팀을 연다. 실제 운영 전 준비를 원할 때는 기존 팀과 분리된 검증용 데이터로 권한을 확인하고, 사용자나 팀을 제외하는 검증도 그 데이터에서 수행한다.

1. 첫 스터디를 평소 회의 도구로 진행한다. 팀장은 원문 링크를 등록하고 마무리에서 둘째 회차에 자료를 이어 온다. 공통 준비 한 건과 한 멤버에게 지정한 준비 한 건을 남긴다.
2. 참가자가 둘째 회차 주소를 확보한 뒤 팀장이 시각을 바꾼다. 참가자가 같은 주소에서 새 시각을 확인하고, 첫 회차 출처와 원문을 직접 찾는 과정을 관찰한다.
3. 각 참가자가 오늘에서 기존 준비를 다시 찾아 착수하는지 확인한다. 공통 준비가 각자 한 건인지, 지정 준비는 담당자만 담을 수 있는지 확인한다. 개인 메모의 내용은 기록에서 가린다.
4. 실제 둘째 스터디를 진행한다. 실행일과 빌드, 총 참가 인원, 역할과 사용 기기, 도움 없이 완료한 인원, 막힌 과제, `통과 / 실패 / 미실행` 및 재검증 조건을 기록한다.

실제 두 회차와 참가자 관찰을 마치면 이 문서에 기록한다.
